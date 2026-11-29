package com.triage.agent.workspace.application;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.triage.agent.shared.OutputRedactor;
import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoRef;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;
import com.triage.agent.workspace.ports.outbound.GitCliPort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Keeps the repositories the app works on in one folder, one sub-folder per repository. Asking
 * for a repository reuses the folder when it is there and clones it when it is not, so every
 * later question finds the same checkout.
 *
 * <p>Nothing here can lose work: a branch is only switched when no tracked file has uncommitted
 * changes, updating is a fast-forward that git itself refuses when it would touch a changed file,
 * a folder that holds something else is never overwritten, and nothing is ever deleted except the
 * app's own half-finished clone.
 */
@Slf4j
@Service
public class WorkspaceUseCase implements WorkspaceInboundPort {

    static final Duration QUICK = Duration.ofSeconds(20);
    static final Duration CHECKOUT_TIMEOUT = Duration.ofMinutes(3);
    /** A repository fetched this recently is not fetched again just for being asked for. */
    static final Duration FETCH_FRESH_FOR = Duration.ofMinutes(10);
    static final int MAX_REPOS = 200;
    static final int MAX_BRANCHES = 500;
    static final int MAX_CONFIG_BYTES = 1_000_000;
    static final String CLONING_PREFIX = ".cloning-";

    static final Pattern BRANCH = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._/+@-]{0,199}");
    private static final Pattern REMOTE_SECTION = Pattern.compile("\\[\\s*remote\\s+\"origin\"\\s*\\]");
    private static final Pattern URL_LINE = Pattern.compile("\\s*url\\s*=\\s*(.+?)\\s*");
    static final Pattern NO_LOGIN = Pattern.compile("(?i)authentication failed|could not read username|"
            + "could not read password|permission denied|terminal prompts disabled|invalid credentials|"
            + "host key verification failed|access denied|HTTP 40[13]|returned error: 40[13]");
    static final Pattern NOT_FOUND = Pattern.compile("(?i)repository not found|not found|"
            + "does not appear to be a git repository|returned error: 404");
    static final Pattern UNREACHABLE = Pattern.compile("(?i)could not resolve host|connection timed out|"
            + "network is unreachable|connection refused|operation timed out|failed to connect|no route to host");

    private final GitCliPort git;
    private final Clock clock;
    private final String configuredDirectory;
    private final String configuredBase;
    private final Set<String> configuredHosts;
    private final Duration cloneTimeout;
    private final Duration fetchTimeout;
    private final SecureRandom random = new SecureRandom();
    /** One lock per folder, so two requests for the same repository never clone it twice. */
    private final Map<String, Object> locks = new ConcurrentHashMap<>();

    public WorkspaceUseCase(GitCliPort git, Clock clock,
            @Value("${triage.workspace.dir:${user.home}/triage-workspace}") String directory,
            @Value("${triage.workspace.git-base:}") String gitBase,
            @Value("${triage.workspace.trusted-hosts:github.com}") String trustedHosts,
            @Value("${triage.workspace.clone-timeout-seconds:900}") int cloneTimeoutSeconds,
            @Value("${triage.workspace.fetch-timeout-seconds:120}") int fetchTimeoutSeconds) {
        this.git = git;
        this.clock = clock;
        this.configuredDirectory = directory == null ? "" : directory.strip();
        this.configuredBase = gitBase == null ? "" : gitBase.strip();
        Set<String> hosts = new LinkedHashSet<>();
        Arrays.stream((trustedHosts == null ? "" : trustedHosts).split("[,\\s]+"))
                .map(host -> host.strip().toLowerCase(Locale.ROOT))
                .filter(host -> !host.isEmpty())
                .forEach(hosts::add);
        this.configuredHosts = java.util.Collections.unmodifiableSet(hosts);
        this.cloneTimeout = Duration.ofSeconds(Math.max(10, cloneTimeoutSeconds));
        this.fetchTimeout = Duration.ofSeconds(Math.max(5, fetchTimeoutSeconds));
    }

    // ── the folder ───────────────────────────────────────────────────────────

    @Override
    public Path directory() {
        Path path = configuredPath();
        try {
            Files.createDirectories(path);
        } catch (IOException e) {
            throw new IllegalStateException("The workspace folder " + path + " could not be created: " + e.getMessage());
        }
        return path;
    }

    private Path configuredPath() {
        String text = configuredDirectory.isEmpty() ? "~/triage-workspace" : configuredDirectory;
        if (text.equals("~") || text.startsWith("~/")) {
            text = System.getProperty("user.home", "") + text.substring(1);
        }
        return Path.of(text).toAbsolutePath().normalize();
    }

    @Override
    public Mono<WorkspaceStatus> status() {
        return Mono.fromCallable(this::statusNow).subscribeOn(Schedulers.boundedElastic());
    }

    private WorkspaceStatus statusNow() {
        String binary = git.binary().orElse(null);
        Path directory;
        try {
            directory = directory();
        } catch (IllegalStateException e) {
            return new WorkspaceStatus(configuredPath().toString(), binary != null, binary, null, gitBase(List.of()),
                    List.copyOf(configuredHosts), List.of(), e.getMessage());
        }
        List<Path> folders = repoFolders(directory);
        String base = gitBase(folders);
        List<String> hosts = List.copyOf(trustedHosts(folders));
        if (binary == null) {
            return new WorkspaceStatus(directory.toString(), false, null, null, base, hosts, List.of(),
                    "git was not found on this Mac. In Terminal, run xcode-select --install, then reload this page.");
        }
        String version = null;
        try {
            ProcessRunner.Output output = run(null, QUICK, "--version");
            Matcher matcher = Pattern.compile("(\\d+\\.\\d+(?:\\.\\d+)?)").matcher(output.stdout());
            version = output.succeeded() && matcher.find() ? matcher.group(1) : null;
        } catch (IllegalStateException e) {
            log.debug("git --version failed", e);
        }
        List<Repo> repos = folders.stream().map(this::describe).toList();
        return new WorkspaceStatus(directory.toString(), true, binary, version, base, hosts, repos, null);
    }

    /** The repositories in the workspace: its sub-folders that have a .git inside, by name. */
    static List<Path> repoFolders(Path directory) {
        try (Stream<Path> children = Files.list(directory)) {
            return children
                    .filter(child -> !child.getFileName().toString().startsWith(".") && isRepo(child))
                    .sorted(Comparator.comparing(child -> child.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .limit(MAX_REPOS)
                    .toList();
        } catch (IOException | UncheckedIOException e) {
            return List.of();
        }
    }

    private static boolean isRepo(Path folder) {
        return Files.isDirectory(folder) && Files.exists(folder.resolve(".git"));
    }

    // ── where repositories come from ─────────────────────────────────────────

    /** What {@code owner/name} is cloned from: the setting, else what the workspace already uses. */
    private String gitBase(List<Path> folders) {
        if (RepoRef.validBase(configuredBase)) {
            return configuredBase;
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Path folder : folders) {
            String base = baseOf(originUrl(folder));
            if (base != null) {
                counts.merge(base, 1, Integer::sum);
            }
        }
        return counts.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey)
                .orElse(RepoRef.DEFAULT_BASE);
    }

    /** {@code https://host}, {@code ssh://git@host:port} or {@code git@host} for an origin URL. */
    static String baseOf(String originUrl) {
        RepoRef origin = RepoRef.ofOrigin(originUrl);
        if (origin == null || RepoRef.LOCAL.equals(origin.host())) {
            return null;
        }
        String url = originUrl.strip();
        Matcher https = Pattern.compile("(?i)(https://)(?:[^@/\\s]*@)?([^/\\s]+)/.*").matcher(url);
        if (https.matches()) {
            return "https://" + https.group(2).toLowerCase(Locale.ROOT);
        }
        Matcher ssh = Pattern.compile("(?i)(ssh://(?:[A-Za-z0-9._-]+@)?[^/\\s]+)/.*").matcher(url);
        if (ssh.matches()) {
            return ssh.group(1);
        }
        Matcher scp = Pattern.compile("((?:[A-Za-z0-9._-]+@)?[A-Za-z0-9.-]+):.*").matcher(url);
        String base = scp.matches() ? scp.group(1) : null;
        return RepoRef.validBase(base) ? base : null;
    }

    private Set<String> trustedHosts(List<Path> folders) {
        Set<String> hosts = new LinkedHashSet<>(configuredHosts);
        if (RepoRef.validBase(configuredBase)) {
            hosts.add(RepoRef.parse("owner/name", configuredBase).host());
        }
        for (Path folder : folders) {
            RepoRef origin = RepoRef.ofOrigin(originUrl(folder));
            if (origin != null && !RepoRef.LOCAL.equals(origin.host())) {
                hosts.add(origin.host());
            }
        }
        return hosts;
    }

    /** The origin URL, read from the repository's own config file, so no program has to run. */
    static String originUrl(Path folder) {
        Path config = folder.resolve(".git").resolve("config");
        try {
            if (!Files.isRegularFile(config) || Files.size(config) > MAX_CONFIG_BYTES) {
                return null;
            }
            boolean inOrigin = false;
            for (String line : Files.readAllLines(config, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.startsWith("[")) {
                    inOrigin = REMOTE_SECTION.matcher(trimmed).matches();
                } else if (inOrigin) {
                    Matcher url = URL_LINE.matcher(line);
                    if (url.matches()) {
                        return url.group(1).replaceAll("^\"|\"$", "");
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            log.debug("could not read {}", config, e);
        }
        return null;
    }

    @Override
    public RepoPlan plan(String reference) {
        List<Path> folders = repoFolders(directory());
        RepoRef ref = RepoRef.parse(reference, gitBase(folders));
        Path folder = locate(folders, ref);
        if (isRepo(folder)) {
            return new RepoPlan(folder.getFileName().toString(), true, null, true);
        }
        if (ref.bare()) {
            return new RepoPlan(ref.name(), false, null, true);
        }
        boolean trusted = RepoRef.LOCAL.equals(ref.host()) || trustedHosts(folders).contains(ref.host());
        return new RepoPlan(ref.name(), false, ref.host(), trusted);
    }

    /** The folder for this reference: the one already there, matched without regard to case, or a new one. */
    private Path locate(List<Path> folders, RepoRef ref) {
        return folders.stream()
                .filter(folder -> folder.getFileName().toString().equalsIgnoreCase(ref.name()))
                .findFirst()
                .orElseGet(() -> directory().resolve(ref.name()));
    }

    // ── clone or reuse ───────────────────────────────────────────────────────

    @Override
    public Mono<RepoResult> use(String reference, String branch, boolean update) {
        return Mono.fromCallable(() -> useNow(reference, branch, update)).subscribeOn(Schedulers.boundedElastic());
    }

    private RepoResult useNow(String reference, String branch, boolean update) {
        Path directory = directory();
        List<Path> folders = repoFolders(directory);
        RepoRef ref = RepoRef.parse(reference, gitBase(folders));
        String wanted = branchOrNull(branch);
        if (git.binary().isEmpty()) {
            throw new IllegalStateException("git was not found on this Mac.");
        }
        Path folder = locate(folders, ref);
        Object lock = lockFor(folder);
        synchronized (lock) {
            return isRepo(folder) ? reuse(ref, folder, wanted, update) : cloneNew(ref, directory, folder, wanted, folders);
        }
    }

    /**
     * The lock that makes git work on one repository wait its turn: a clone, a pull, a switch of
     * branch, a commit, a push. Two of them at once would trip over each other's lock file.
     */
    Object lockFor(Path folder) {
        return locks.computeIfAbsent(folder.getFileName().toString().toLowerCase(Locale.ROOT), key -> new Object());
    }

    // ── branches ─────────────────────────────────────────────────────────────

    @Override
    public Mono<RepoBranches> branches(String name, boolean refresh) {
        return Mono.fromCallable(() -> branchesNow(name, refresh)).subscribeOn(Schedulers.boundedElastic());
    }

    private RepoBranches branchesNow(String name, boolean refresh) {
        List<Path> folders = repoFolders(directory());
        String wanted = name == null ? "" : name.strip();
        Path folder = folders.stream()
                .filter(candidate -> candidate.getFileName().toString().equalsIgnoreCase(wanted))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("There is no repository named \"" + wanted
                        + "\" in the workspace."));
        if (git.binary().isEmpty()) {
            throw new IllegalStateException("git was not found on this Mac.");
        }
        Object lock = lockFor(folder);
        synchronized (lock) {
            String note = null;
            if (originUrl(folder) != null && (refresh || fetchIsStale(folder))) {
                ProcessRunner.Output fetched = run(folder, fetchTimeout, "fetch", "--prune", "--no-recurse-submodules", "origin");
                if (!fetched.succeeded()) {
                    note = "Could not fetch from origin, so this list may be out of date: " + brief(fetched);
                }
            }
            // one listing over both kinds, so a branch that only exists here is sorted in with the rest
            ProcessRunner.Output listed = run(folder, QUICK, "for-each-ref", "--sort=-committerdate",
                    "--format=%(refname)", "refs/remotes/origin", "refs/heads");
            if (!listed.succeeded()) {
                throw new IllegalStateException("git could not list the branches: " + brief(listed));
            }
            Set<String> names = new LinkedHashSet<>();
            listed.stdout().lines().forEach(ref -> {
                String branch = ref.startsWith("refs/remotes/origin/") ? ref.substring("refs/remotes/origin/".length())
                        : ref.startsWith("refs/heads/") ? ref.substring("refs/heads/".length()) : "";
                if (!branch.isEmpty() && !branch.equals("HEAD")) {
                    names.add(branch);
                }
            });
            return new RepoBranches(folder.getFileName().toString(), inspect(folder).repo().branch(),
                    names.stream().limit(MAX_BRANCHES).toList(), names.size(), note);
        }
    }

    private static String branchOrNull(String branch) {
        String value = branch == null ? "" : branch.strip();
        if (value.isEmpty()) {
            return null;
        }
        if (!BRANCH.matcher(value).matches() || value.contains("..") || value.endsWith("/") || value.endsWith(".lock")) {
            throw new IllegalArgumentException("\"" + value + "\" is not a branch name this app accepts.");
        }
        return value;
    }

    private RepoResult cloneNew(RepoRef ref, Path directory, Path folder, String branch, List<Path> folders) {
        if (ref.bare()) {
            String present = folders.isEmpty() ? "The workspace is empty."
                    : "It holds: " + String.join(", ", folders.stream().map(path -> path.getFileName().toString()).toList()) + ".";
            throw new IllegalArgumentException("There is no repository named " + ref.name() + " in the workspace ("
                    + directory + "). " + present + " To clone it, give its clone URL or owner/name.");
        }
        if (Files.exists(folder)) {
            throw new IllegalStateException("The folder " + folder + " exists but is not a git repository. "
                    + "Move it away before cloning " + ref.name() + ".");
        }
        String shownUrl = RepoRef.withoutCredentials(ref.cloneUrl());
        byte[] suffix = new byte[4];
        random.nextBytes(suffix);
        // cloned next to its final place and moved in when complete, so a clone that fails or is
        // stopped never looks like a repository
        Path temporary = directory.resolve(CLONING_PREFIX + ref.name() + "-" + HexFormat.of().formatHex(suffix));
        List<String> args = new ArrayList<>(List.of("clone", "--no-recurse-submodules"));
        if (branch != null) {
            args.addAll(List.of("--branch", branch));
        }
        args.addAll(List.of("--", ref.cloneUrl(), temporary.toString()));
        log.info("cloning {} into {}", shownUrl, folder);
        ProcessRunner.Output output;
        try {
            output = run(directory, cloneTimeout, args.toArray(String[]::new));
        } catch (RuntimeException e) {
            deleteOwnClone(temporary);
            throw e;
        }
        if (!output.succeeded()) {
            deleteOwnClone(temporary);
            log.info("clone of {} failed: {}", shownUrl, brief(output));
            throw new IllegalStateException(cloneFailure(ref, shownUrl, output));
        }
        try {
            Files.move(temporary, folder, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            deleteOwnClone(temporary);
            throw new IllegalStateException("The clone finished but could not be moved to " + folder + ": " + e.getMessage());
        }
        return new RepoResult(describe(folder), true, List.of("Cloned from " + shownUrl + " just now."), true);
    }

    private String cloneFailure(RepoRef ref, String shownUrl, ProcessRunner.Output output) {
        String said = brief(output);
        String hint;
        if (output.timedOut()) {
            return "Cloning " + shownUrl + " took longer than " + cloneTimeout.toMinutes() + " minutes and was stopped.";
        } else if (UNREACHABLE.matcher(said).find()) {
            hint = "Could not reach " + ref.host() + ". Check the network or VPN.";
        } else if (NO_LOGIN.matcher(said).find()) {
            hint = "git has no working login for " + ref.host() + ". In Terminal, run: git ls-remote " + shownUrl
                    + " and sign in once, then try again.";
        } else if (NOT_FOUND.matcher(said).find()) {
            hint = "No repository was found at " + shownUrl + ", or this login may not see it. Check the name.";
        } else {
            hint = "Could not clone " + shownUrl + ".";
        }
        return said.isEmpty() ? hint : hint + " git said: " + said;
    }

    private RepoResult reuse(RepoRef ref, Path folder, String branch, boolean update) {
        String origin = originUrl(folder);
        RepoRef actual = RepoRef.ofOrigin(origin);
        if (!ref.bare() && actual != null && !sameRepository(ref, actual)) {
            throw new IllegalStateException("The folder " + folder + " already holds a different repository ("
                    + RepoRef.withoutCredentials(origin) + "). Rename that folder before cloning " + ref.name()
                    + " from " + ref.host() + ".");
        }
        List<String> notes = new ArrayList<>();
        boolean ok = true;
        notes.add("Already in the workspace, so it was not cloned again.");

        boolean mustBeFresh = update || branch != null;
        if (origin == null) {
            notes.add("It has no origin remote, so nothing was fetched.");
        } else if (mustBeFresh || fetchIsStale(folder)) {
            ProcessRunner.Output fetched = run(folder, fetchTimeout, "fetch", "--prune", "--no-recurse-submodules", "origin");
            if (fetched.succeeded()) {
                notes.add("Fetched from origin just now.");
            } else {
                notes.add("Could not fetch from origin, so it may be out of date: " + brief(fetched));
                ok = !mustBeFresh;
            }
        }

        State state = inspect(folder);
        Repo before = state.repo();
        boolean switched = false;
        if (branch != null && !branch.equals(before.branch())) {
            // files git does not track stay where they are through a switch; edits to tracked files
            // would be carried onto the other branch, which is never what was asked for
            if (state.trackedChanges() > 0) {
                notes.add("Not switched to " + branch + ": there are uncommitted changes on "
                        + (before.branch() == null ? "the current commit" : before.branch()) + ".");
                ok = false;
            } else {
                ProcessRunner.Output checkout = run(folder, CHECKOUT_TIMEOUT, "checkout", branch, "--");
                if (checkout.succeeded()) {
                    notes.add("Switched to " + branch + ".");
                    switched = true;
                } else {
                    notes.add("Could not switch to " + branch + ": " + brief(checkout));
                    ok = false;
                }
            }
        }

        Repo now = switched ? describe(folder) : before;
        int behind = now.behind() == null ? 0 : now.behind();
        if (behind > 0 && (update || switched)) {
            // a fast-forward keeps local files; git refuses it when a new commit touches one of them
            ProcessRunner.Output merged = run(folder, CHECKOUT_TIMEOUT, "merge", "--ff-only", "@{u}");
            if (merged.succeeded()) {
                notes.add("Fast-forwarded " + commits(behind) + " to " + now.upstream() + ".");
            } else {
                notes.add("Not updated, " + commits(behind) + " behind " + now.upstream() + ". git said: " + brief(merged));
                ok = false;
            }
            now = describe(folder);
        } else if (behind > 0) {
            notes.add(commits(behind) + " behind " + now.upstream() + ". Ask for an update to fast-forward.");
        } else if (update && now.upstream() == null) {
            notes.add("Nothing to update: " + (now.branch() == null ? "no branch is checked out" : now.branch() + " follows no remote branch") + ".");
        }
        return new RepoResult(now, false, List.copyOf(notes), ok);
    }

    private static String commits(int count) {
        return count == 1 ? "1 commit" : count + " commits";
    }

    /** Two references to one repository: the same server and name, whichever protocol is used. */
    static boolean sameRepository(RepoRef wanted, RepoRef actual) {
        if (wanted.identity().equals(actual.identity())) {
            return true;
        }
        if (RepoRef.LOCAL.equals(wanted.host()) || RepoRef.LOCAL.equals(actual.host())) {
            return false;
        }
        return hostName(wanted.host()).equals(hostName(actual.host())) && wanted.name().equalsIgnoreCase(actual.name());
    }

    private static String hostName(String host) {
        int colon = host.indexOf(':');
        return colon < 0 ? host : host.substring(0, colon);
    }

    private boolean fetchIsStale(Path folder) {
        Instant fetched = fetchedAt(folder);
        return fetched == null || fetched.isBefore(clock.instant().minus(FETCH_FRESH_FOR));
    }

    private static Instant fetchedAt(Path folder) {
        try {
            Path head = folder.resolve(".git").resolve("FETCH_HEAD");
            return Files.isRegularFile(head) ? Files.getLastModifiedTime(head).toInstant() : null;
        } catch (IOException e) {
            return null;
        }
    }

    // ── what a repository looks like now ─────────────────────────────────────

    /**
     * @param trackedChanges files git tracks that have uncommitted changes; untracked files are
     *                       counted in the repository's own total only
     */
    private record State(Repo repo, int trackedChanges) {
    }

    private Repo describe(Path folder) {
        return inspect(folder).repo();
    }

    private State inspect(Path folder) {
        String name = folder.getFileName().toString();
        String origin = originUrl(folder);
        RepoRef from = RepoRef.ofOrigin(origin);
        String branch = null;
        String upstream = null;
        Integer ahead = null;
        Integer behind = null;
        int changed = 0;
        int tracked = 0;
        String commit = null;
        String committedAt = null;
        String subject = null;
        try {
            ProcessRunner.Output status = run(folder, QUICK, "status", "--porcelain=v2", "--branch");
            if (status.succeeded()) {
                for (String line : status.stdout().split("\n")) {
                    if (line.startsWith("# branch.head ")) {
                        String head = line.substring("# branch.head ".length()).strip();
                        branch = head.equals("(detached)") ? null : head;
                    } else if (line.startsWith("# branch.upstream ")) {
                        upstream = line.substring("# branch.upstream ".length()).strip();
                    } else if (line.startsWith("# branch.ab ")) {
                        Matcher counts = Pattern.compile("\\+(\\d+) -(\\d+)").matcher(line);
                        if (counts.find()) {
                            ahead = Integer.valueOf(counts.group(1));
                            behind = Integer.valueOf(counts.group(2));
                        }
                    } else if (!line.isBlank() && !line.startsWith("#")) {
                        changed++;
                        if (!line.startsWith("?") && !line.startsWith("!")) {
                            tracked++;
                        }
                    }
                }
            }
            ProcessRunner.Output last = run(folder, QUICK, "log", "-1", "--format=%h%x1f%cI%x1f%s");
            if (last.succeeded()) {
                String[] parts = last.stdout().strip().split("\u001f", 3);
                if (parts.length == 3) {
                    commit = parts[0];
                    committedAt = parts[1];
                    subject = parts[2].length() > 120 ? parts[2].substring(0, 119) + "…" : parts[2];
                }
            }
        } catch (IllegalStateException e) {
            log.debug("could not read the state of {}", folder, e);
        }
        Instant fetched = fetchedAt(folder);
        Repo repo = new Repo(name, folder.toString(), RepoRef.withoutCredentials(origin), from == null ? null : from.host(),
                branch, commit, committedAt, subject, upstream, ahead, behind, changed,
                fetched == null ? null : fetched.toString());
        return new State(repo, tracked);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private ProcessRunner.Output run(Path folder, Duration timeout, String... args) {
        try {
            ProcessRunner.Output output = git.run(folder, List.of(args), timeout).block(timeout.plusSeconds(10));
            if (output == null) {
                throw new IllegalStateException("git gave no result.");
            }
            return output;
        } catch (IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalStateException("git could not be run: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** The last lines git printed, without credentials, short enough to show. */
    static String brief(ProcessRunner.Output output) {
        if (output.timedOut()) {
            return "it took too long and was stopped.";
        }
        String text = (output.stderr().isBlank() ? output.stdout() : output.stderr()).strip();
        text = OutputRedactor.redact(text.replaceAll("(?i)(://)[^@/\\s]*@", "$1")).replaceAll("\\s*\\n\\s*", " ");
        return text.length() <= 500 ? text : "…" + text.substring(text.length() - 500);
    }

    /** Removes a clone this app started and did not finish. Refuses anything else. */
    private static void deleteOwnClone(Path temporary) {
        if (!temporary.getFileName().toString().startsWith(CLONING_PREFIX) || !Files.exists(temporary)) {
            return;
        }
        try {
            Files.walkFileTree(temporary, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path folder, IOException error) throws IOException {
                    Files.delete(folder);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("could not remove the unfinished clone {}", temporary, e);
        }
    }
}
