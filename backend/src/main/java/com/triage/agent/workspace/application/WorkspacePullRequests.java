package com.triage.agent.workspace.application;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.triage.agent.shared.OutputRedactor;
import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.application.WorkspaceChanges.Entry;
import com.triage.agent.workspace.application.WorkspaceChanges.Listing;
import com.triage.agent.workspace.domain.PullRequestAddress;
import com.triage.agent.workspace.domain.PullRequestPlan;
import com.triage.agent.workspace.domain.PullRequestPlan.Commit;
import com.triage.agent.workspace.domain.PullRequestPlan.HostKind;
import com.triage.agent.workspace.domain.PullRequestPlan.Identity;
import com.triage.agent.workspace.domain.PullRequestPlan.Remote;
import com.triage.agent.workspace.domain.PullRequestStep;
import com.triage.agent.workspace.domain.RepoRef;
import com.triage.agent.workspace.ports.outbound.GitCliPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Turns what is changed in one repository of the workspace into a pull request, one step at a
 * time: the changes go to a new branch and are committed, the branch is pushed, and the person is
 * given the address where the request is created in their browser.
 *
 * <p>Each step runs only when it is asked for, and asking is the person's own click. The app holds
 * no token and talks to no hosting service: git commits and pushes with the name and the logins
 * the person already has.
 *
 * <p>What can never happen here: a commit onto the branch the work started from, a push of any
 * branch the app did not make, a forced push, a rewritten commit, a skipped hook. A branch the app
 * made is told from any other by a note in the repository's own git settings, see
 * {@link OwnBranch}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkspacePullRequests {

    /** A push goes over the network, perhaps a VPN, and the repository's own checks may run before it. */
    static final Duration PUSH_TIMEOUT = Duration.ofMinutes(5);
    static final int MAX_MESSAGE_CHARS = 20_000;
    static final int MAX_BRANCH_CHARS = 100;
    /** More than the page ever lists, and still short enough to hand to git as arguments. */
    static final int MAX_FILES = 1_000;
    static final int MAX_PATH_CHARS = 1_000;
    static final int MAX_COMMITS = 20;
    /** How far back the first commit of a branch is looked for. */
    static final int MAX_BRANCH_COMMITS = 200;
    static final int MAX_SUBJECT_CHARS = 200;
    static final int MAX_OUTPUT_CHARS = 4_000;

    private static final Pattern NO_IDENTITY = Pattern.compile("(?i)please tell me who you are|empty ident name|"
            + "unable to auto-detect email address|no email was given|no name was given");
    private static final Pattern MAY_NOT_PUSH = Pattern.compile("(?i)permission to \\S+ denied|returned error: 403|"
            + "not allowed to push|you are not allowed|insufficient permission|write access to repository not granted");
    private static final Pattern SERVER_SAID_NO = Pattern.compile("(?i)protected branch|hook declined|"
            + "remote rejected|GH0\\d\\d|push declined");
    private static final Pattern SERVER_IS_AHEAD = Pattern.compile("(?i)non-fast-forward|fetch first|"
            + "tip of your current branch is behind");

    private final WorkspaceUseCase workspace;
    private final GitCliPort git;

    // ── where it stands ──────────────────────────────────────────────────────

    /**
     * @param name the folder name of a repository in the workspace
     * @return where it stands; a name that is not a repository there, and a repository git cannot
     *         read, come back with a sentence saying so. Never an error.
     */
    public Mono<PullRequestPlan> plan(String name) {
        return Mono.fromCallable(() -> planNow(name)).subscribeOn(Schedulers.boundedElastic());
    }

    private PullRequestPlan planNow(String name) {
        Found found = find(name);
        return found.problem() != null ? PullRequestPlan.unknown(found.shown(), found.problem()) : planOf(found);
    }

    /** The plan, or one that says why there is none. */
    private PullRequestPlan planOf(Found found) {
        try {
            return read(found).plan();
        } catch (IllegalStateException e) {
            log.debug("could not read {} for a pull request", found.folder(), e);
            return PullRequestPlan.unknown(found.shown(), e.getMessage());
        } catch (RuntimeException e) {
            log.warn("reading {} for a pull request failed", found.folder(), e);
            return PullRequestPlan.unknown(found.shown(), found.shown() + " could not be read. Try again.");
        }
    }

    /**
     * A step that cannot go on. The message is a sentence for the person; what git printed, when
     * it printed anything, is kept apart from it.
     */
    private static final class Stopped extends IllegalStateException {

        private final transient String output;

        Stopped(String problem, String output) {
            super(problem);
            this.output = output;
        }
    }

    /** What git printed when a step stopped; null when the stop had nothing of git's to show. */
    private static String printed(IllegalStateException stop) {
        return stop instanceof Stopped stopped ? stopped.output : null;
    }

    /** Points at git's own lines, which the page folds under the sentence, when there are any. */
    private static String below(String output) {
        return output == null ? "" : " What git said is below.";
    }

    /**
     * @param shown   the name as it was asked for, safe to say back
     * @param folder  the repository's folder; null when there is a problem
     * @param problem why there is nothing to work with
     */
    private record Found(String shown, Path folder, String problem) {
    }

    /** Only a folder the workspace lists can be named, so no name leads out of it. */
    private Found find(String name) {
        String wanted = name == null ? "" : name.strip();
        String shown = WorkspaceChanges.shown(wanted);
        List<Path> folders;
        try {
            folders = WorkspaceUseCase.repoFolders(workspace.directory());
        } catch (IllegalStateException e) {
            return new Found(shown, null, e.getMessage());
        }
        Path folder = folders.stream()
                .filter(candidate -> candidate.getFileName().toString().equalsIgnoreCase(wanted))
                .findFirst().orElse(null);
        if (folder == null) {
            return new Found(shown, null, "There is no repository " + shown + " in the workspace folder.");
        }
        if (git.binary().isEmpty()) {
            return new Found(shown, null, WorkspaceChanges.NO_GIT);
        }
        return new Found(shown, folder, null);
    }

    /**
     * A repository as git describes it right now.
     *
     * @param listing what is changed, and the branch
     * @param notes   what the app noted in its git settings
     * @param origin  the origin URL as the settings hold it; null without one
     */
    private record State(Found found, Listing listing, OwnBranch.Notes notes, String origin, PullRequestPlan plan) {

        String branch() {
            return listing.branch();
        }

        boolean upstreamThere() {
            return listing.ahead() != null;
        }
    }

    private State read(Found found) {
        String name = found.shown();
        Path folder = found.folder();
        // the same guard the changes use: a folder whose .git is no repository must not be answered
        // for by a repository above it
        ProcessRunner.Output root = ask(folder, "rev-parse", "--show-cdup");
        if (!root.succeeded()) {
            throw unreadable(found, root);
        }
        if (!root.stdout().isBlank()) {
            throw new IllegalStateException(name + " is not a repository by itself: git finds none in it,"
                    + " only one in a folder above it. Clone it again, or take the folder out of the workspace.");
        }
        ProcessRunner.Output listed = ask(folder, "status", "--porcelain=v2", "--branch", "-z", "--untracked-files=all");
        if (!listed.succeeded()) {
            throw unreadable(found, listed);
        }
        Listing listing = Listing.parse(listed.stdout(), listed.truncated());
        OwnBranch.Git asking = args -> ask(folder, args);
        OwnBranch.Notes notes = OwnBranch.notes(asking);
        String origin = WorkspaceUseCase.originUrl(folder);

        String branch = listing.branch();
        String recorded = notes.baseOf(branch);
        boolean own = recorded != null;
        String base = own ? recorded : branch;
        boolean pushed = own && listing.ahead() != null;

        int unpushed = 0;
        List<Commit> commits = List.of();
        String title = null;
        String description = null;
        if (branch != null && !listing.initial()) {
            String baseRef = own ? OwnBranch.baseRef(asking, base) : null;
            if (listing.ahead() != null) {
                unpushed = listing.ahead();
                commits = unpushed > 0 ? commits(folder, "@{upstream}..HEAD") : List.of();
            } else if (baseRef != null) {
                unpushed = OwnBranch.count(asking, baseRef + "..HEAD");
                commits = unpushed > 0 ? commits(folder, baseRef + "..HEAD") : List.of();
            }
            if (baseRef != null) {
                String[] first = firstMessage(folder, baseRef + "..HEAD");
                title = first[0];
                description = first[1];
            }
        }

        String host = PullRequestAddress.host(origin);
        String web = PullRequestAddress.web(origin);
        HostKind kind = web == null ? HostKind.UNKNOWN
                : notes.hostKind() != null ? notes.hostKind() : PullRequestAddress.kindByName(host);
        String url = pushed ? PullRequestAddress.create(kind, web, base, branch, title, description) : null;

        String problem = null;
        if (branch == null) {
            problem = "No branch is checked out in " + name + ": git is on a commit by itself. Switch it to a branch"
                    + " first, and a pull request can start from there.";
        } else if (listing.initial()) {
            problem = name + " has no commit yet, so there is no branch a pull request could go into.";
        } else if (origin == null) {
            problem = name + " has no origin, so there is nowhere to push a branch to.";
        }
        PullRequestPlan plan = new PullRequestPlan(name, branch, base, own, listing.entries().size(), unpushed, pushed,
                commits, new Identity(notes.userName(), notes.userEmail()), new Remote(host, kind, web), url, title,
                description, problem);
        return new State(found, listing, notes, origin, plan);
    }

    /** The commits in a range, newest first, no more than are shown. */
    private List<Commit> commits(Path folder, String range) {
        ProcessRunner.Output logged = ask(folder, "log", "--max-count=" + MAX_COMMITS, "--format=%h%x1f%s%x1e", range);
        if (!logged.succeeded()) {
            return List.of();
        }
        List<Commit> commits = new ArrayList<>();
        for (String record : logged.stdout().split("\u001e")) {
            String[] parts = record.strip().split("\u001f", 2);
            if (parts.length == 2 && !parts[0].isBlank()) {
                commits.add(new Commit(parts[0], brief(parts[1], MAX_SUBJECT_CHARS)));
            }
        }
        return List.copyOf(commits);
    }

    /** The first line and the rest of the oldest commit in a range; nulls when the range is empty. */
    private String[] firstMessage(Path folder, String range) {
        // git cuts the list before it turns it round, so on a very long branch this is the oldest of
        // the newest commits, which is as good a title as any
        ProcessRunner.Output logged = ask(folder, "log", "--reverse", "--max-count=" + MAX_BRANCH_COMMITS,
                "--format=%s%x1f%b%x1e", range);
        if (!logged.succeeded()) {
            return new String[] { null, null };
        }
        String first = logged.stdout().split("\u001e", 2)[0];
        String[] parts = first.split("\u001f", 2);
        String subject = parts[0].strip();
        String body = parts.length == 2 ? parts[1].strip() : "";
        return new String[] { subject.isEmpty() ? null : subject, body.isEmpty() ? null : body };
    }

    private static String brief(String text, int limit) {
        String line = text.strip();
        return line.length() <= limit ? line : line.substring(0, limit - 1) + "…";
    }

    // ── commit ───────────────────────────────────────────────────────────────

    /**
     * Commits the chosen files. On the branch the work started from, it first makes the new branch
     * {@code branch}, carrying the changes along, and notes where it was cut from. On a branch the
     * app made, the commit goes onto it and {@code branch} has to be its name.
     *
     * <p>With no files it moves commits that are already there instead: when the branch the work
     * started from has commits its upstream does not have (an agent committed on it), the new
     * branch is made where they are and the old one is set back to its upstream. Nothing is lost,
     * the commits are on the new branch.
     *
     * @param files paths from the repository's folder down; each has to be changed right now
     * @return never an error: what was refused, or what git said, is in the answer
     */
    public Mono<PullRequestStep> commit(String name, String branch, String message, List<String> files) {
        return Mono.fromCallable(() -> commitNow(name, branch, message, files)).subscribeOn(Schedulers.boundedElastic());
    }

    private PullRequestStep commitNow(String name, String branch, String message, List<String> files) {
        Found found = find(name);
        if (found.problem() != null) {
            return refused(PullRequestPlan.unknown(found.shown(), found.problem()), found.problem());
        }
        // one job in a repository at a time, the pull of a picked repository included
        synchronized (workspace.lockFor(found.folder())) {
            try {
                return commitLocked(found, branch, message, files);
            } catch (IllegalStateException e) {
                return new PullRequestStep(planOf(found), false, e.getMessage(), printed(e));
            } catch (RuntimeException e) {
                log.warn("a commit in {} failed", found.folder(), e);
                return refused(planOf(found), "The commit in " + found.shown() + " could not be made. Try again.");
            }
        }
    }

    private PullRequestStep commitLocked(Found found, String branchAsked, String messageAsked, List<String> filesAsked) {
        String name = found.shown();
        Path folder = found.folder();
        State state = read(found);
        PullRequestPlan plan = state.plan();
        if (plan.problem() != null) {
            return refused(plan, plan.problem());
        }
        String current = state.branch();
        boolean own = plan.ownBranch();
        List<Entry> entries = state.listing().entries();
        List<String> unsettled = entries.stream().filter(entry -> entry.kind() == 'u').map(Entry::path).toList();
        if (!unsettled.isEmpty()) {
            return refused(plan, name + " has " + (unsettled.size() == 1 ? "a file" : "files") + " a merge left unsettled ("
                    + String.join(", ", unsettled.stream().limit(3).toList()) + (unsettled.size() > 3 ? ", …" : "")
                    + "). Settle that first, then commit.");
        }

        // ── the branch ──
        String branch = branchAsked == null ? "" : branchAsked.strip();
        if (own) {
            if (!branch.equals(current)) {
                return refused(plan, name + " is on " + current + ", a branch made here for a pull request into "
                        + plan.base() + ". The commit goes onto " + current + ".");
            }
        } else {
            if (branch.isEmpty()) {
                return refused(plan, "Give the new branch a name first.");
            }
            if (branch.equals(current)) {
                return refused(plan, current + " is the branch the work started from. A pull request needs a branch"
                        + " of its own, so give the new branch another name.");
            }
            String nameProblem = branchNameProblem(folder, branch);
            if (nameProblem != null) {
                return refused(plan, nameProblem);
            }
            String taken = taken(folder, branch);
            if (taken != null) {
                return refused(plan, taken);
            }
        }

        // ── what goes in ──
        List<String> files;
        try {
            files = chosen(filesAsked, entries);
        } catch (IllegalArgumentException e) {
            return refused(plan, e.getMessage());
        }
        int ahead = state.listing().ahead() == null ? 0 : state.listing().ahead();
        boolean carriesCommits = !own && ahead > 0;
        boolean moveOnly = files.isEmpty();
        if (moveOnly && !carriesCommits) {
            return refused(plan, entries.isEmpty() ? "Nothing is changed in " + name + " that could be committed."
                    : "Choose at least one file to commit.");
        }
        String message = "";
        if (!moveOnly) {
            message = (messageAsked == null ? "" : messageAsked).replace("\r\n", "\n").replace('\r', '\n').strip();
            if (message.isEmpty()) {
                return refused(plan, "Write a message for the commit first.");
            }
            if (message.length() > MAX_MESSAGE_CHARS) {
                return refused(plan, "The commit message is longer than 20,000 characters. Shorten it.");
            }
            if (message.chars().anyMatch(c -> (c < ' ' && c != '\n' && c != '\t') || c == 0x7f)) {
                return refused(plan, "The commit message has characters in it that git cannot take. Type it again as plain text.");
            }
            // git would make up a name from the Mac's own when none is set, and that is not who the person is
            if (plan.identity().name() == null || plan.identity().email() == null) {
                return refused(plan, NO_NAME);
            }
        }

        // ── the new branch ──
        // set when the started branch could not be set back: the step is done all the same
        String aside = null;
        String asideOutput = null;
        if (!own) {
            String key = "branch." + branch + "." + OwnBranch.BASE_KEY;
            // noted first: a branch that exists without its note would look like somebody else's
            ProcessRunner.Output noted = run(folder, WorkspaceUseCase.QUICK, "config", key, current);
            if (!noted.succeeded()) {
                String output = said(noted);
                return new PullRequestStep(plan, false, "The branch " + branch + " was not made: git could not note"
                        + " where it starts. Nothing was changed." + below(output), output);
            }
            ProcessRunner.Output made = run(folder, WorkspaceUseCase.CHECKOUT_TIMEOUT, "switch", "-c", branch);
            if (!made.succeeded()) {
                run(folder, WorkspaceUseCase.QUICK, "config", "--unset", key);
                String output = said(made);
                return new PullRequestStep(plan, false, "git could not make the branch " + branch
                        + ". Nothing was changed." + below(output), output);
            }
            log.info("made the branch {} in {} for a pull request into {}", branch, folder, current);
            if (carriesCommits) {
                // the commits that were made on the started branch are on the new one now; the started
                // branch goes back to where its upstream is, so the next pull of it is clean
                ProcessRunner.Output back = run(folder, WorkspaceUseCase.QUICK, "branch", "--no-track", "-f", current,
                        current + "@{upstream}");
                if (!back.succeeded()) {
                    log.warn("could not set {} back to its upstream in {}: {}", current, folder, WorkspaceUseCase.brief(back));
                    asideOutput = said(back);
                    aside = "The commits are on " + branch + " now. " + current + " still holds them too, because git"
                            + " could not set it back to " + state.listing().upstream() + "." + below(asideOutput);
                }
            }
        }
        if (moveOnly) {
            return new PullRequestStep(planOf(found), true, aside, asideOutput);
        }

        // ── the commit ──
        // only what is not staged yet is taken now: git refuses a path that is gone from the folder
        // and from the index alike, as a file is whose removal was staged before
        List<String> unstaged = entries.stream()
                .filter(entry -> files.contains(entry.path()) && (entry.kind() == '?' || entry.y() != '.'))
                .map(Entry::path).toList();
        if (!unstaged.isEmpty()) {
            List<String> toStage = new ArrayList<>(List.of("--literal-pathspecs", "add", "-A", "--"));
            toStage.addAll(unstaged);
            ProcessRunner.Output staged = run(folder, WorkspaceUseCase.CHECKOUT_TIMEOUT, toStage.toArray(String[]::new));
            if (!staged.succeeded()) {
                String output = said(staged);
                return new PullRequestStep(planOf(found), false, "git could not take the files for the commit."
                        + below(output) + stays(branch, own), output);
            }
        }
        // the chosen paths and nothing else, whatever else is staged; the page names a moved file by
        // its new path alone, so the old one goes with it and the commit holds the move
        Set<String> paths = new LinkedHashSet<>(files);
        for (Entry entry : entries) {
            if (entry.orig() != null && files.contains(entry.path())) {
                paths.add(entry.orig());
            }
        }
        // git stops at a path it has nothing of, so it is asked which of them it has something for
        List<String> toCompare = new ArrayList<>(List.of("--literal-pathspecs", "diff", "--cached", "--name-only",
                "--no-renames", "-z", "--"));
        toCompare.addAll(paths);
        ProcessRunner.Output compared = ask(folder, toCompare.toArray(String[]::new));
        if (!compared.succeeded()) {
            String output = said(compared);
            return new PullRequestStep(planOf(found), false, "git could not say what is ready for the commit."
                    + below(output) + stays(branch, own), output);
        }
        Set<String> ready = new HashSet<>(Arrays.asList(compared.stdout().split("\u0000")));
        paths.retainAll(ready);
        if (paths.isEmpty()) {
            return new PullRequestStep(planOf(found), false, "The chosen files are as the last commit has them by now,"
                    + " so there is nothing of them to commit. Refresh the list of changes."
                    + (own ? "" : " The new branch " + branch + " is there all the same, and " + name + " is on it."), null);
        }
        List<String> toCommit = new ArrayList<>(List.of("--literal-pathspecs", "commit", "-q", "-m", message, "--only", "--"));
        toCommit.addAll(paths);
        ProcessRunner.Output committed = run(folder, WorkspaceUseCase.CHECKOUT_TIMEOUT, toCommit.toArray(String[]::new));
        if (!committed.succeeded()) {
            String output = said(committed);
            String why;
            if (committed.timedOut()) {
                why = "The commit took longer than " + WorkspaceUseCase.CHECKOUT_TIMEOUT.toMinutes()
                        + " minutes and was stopped." + stays(branch, own);
            } else if (NO_IDENTITY.matcher(committed.stderr() + "\n" + committed.stdout()).find()) {
                why = NO_NAME;
            } else {
                why = "git did not make the commit. A check of the repository's own may have refused it."
                        + below(output) + stays(branch, own);
            }
            return new PullRequestStep(planOf(found), false, why, output);
        }
        log.info("committed {} file(s) on {} in {}", files.size(), branch, folder);
        return new PullRequestStep(planOf(found), true, aside, asideOutput);
    }

    private static final String NO_NAME = "git does not know yet who you are, so it cannot sign a commit. In Terminal, run:"
            + " git config --global user.name \"Your Name\" and then: git config --global user.email \"you@example.com\""
            + " (your own name and work email), then commit again.";

    /** Where the changes are after a step that did not finish. */
    private static String stays(String branch, boolean own) {
        return own ? " Your changes are still there, on " + branch + "."
                : " Your changes are still there, now on the new branch " + branch + ".";
    }

    /** Why this cannot be the name of a new branch; null when it can. */
    private String branchNameProblem(Path folder, String branch) {
        String example = " Use letters, digits, dashes and slashes, for example triage/fix-pricing-url.";
        if (branch.length() > MAX_BRANCH_CHARS) {
            return "A branch name can be at most " + MAX_BRANCH_CHARS + " characters long.";
        }
        if (branch.startsWith("-")) {
            return "A branch name cannot start with a dash." + example;
        }
        String shown = WorkspaceChanges.shown(branch);
        if (!WorkspaceUseCase.BRANCH.matcher(branch).matches() || branch.contains("..") || branch.endsWith("/")
                || branch.endsWith(".lock") || branch.equalsIgnoreCase("HEAD")) {
            return "\"" + shown + "\" cannot be the name of a branch." + example;
        }
        // git has the last word, and it must mean this very name and not a short way to another
        ProcessRunner.Output checked = run(folder, WorkspaceUseCase.QUICK, "check-ref-format", "--branch", branch);
        if (!checked.succeeded() || !checked.stdout().strip().equals(branch)) {
            return "\"" + shown + "\" cannot be the name of a branch." + example;
        }
        return null;
    }

    /** A sentence when a branch of this name is there already, here or on the server; otherwise null. */
    private String taken(Path folder, String branch) {
        String local = "refs/heads/" + branch;
        String remote = "refs/remotes/origin/" + branch;
        ProcessRunner.Output listed = ask(folder, "for-each-ref", "--format=%(refname)", local, remote);
        if (!listed.succeeded()) {
            String output = said(listed);
            throw new Stopped("git could not check whether a branch named " + WorkspaceChanges.shown(branch)
                    + " is there already. Try again." + below(output), output);
        }
        List<String> refs = listed.stdout().lines().map(String::strip).toList();
        if (refs.stream().anyMatch(ref -> ref.equalsIgnoreCase(local))) {
            return "There is a branch " + branch + " here already. Give the new branch another name.";
        }
        if (refs.stream().anyMatch(ref -> ref.equalsIgnoreCase(remote))) {
            return "There is a branch " + branch + " on the server already. Give the new branch another name.";
        }
        return null;
    }

    /**
     * The files to commit, each once, in the order given.
     *
     * @throws IllegalArgumentException with a sentence for the person when one cannot go in
     */
    private static List<String> chosen(List<String> asked, List<Entry> entries) {
        Set<String> changed = new LinkedHashSet<>();
        entries.forEach(entry -> changed.add(entry.path()));
        Set<String> files = new LinkedHashSet<>();
        for (String raw : asked == null ? List.<String>of() : asked) {
            String path = raw == null ? "" : raw;
            String shown = WorkspaceChanges.shown(path.length() > 200 ? path.substring(0, 200) + "…" : path);
            if (path.isBlank()) {
                throw new IllegalArgumentException("One of the files to commit has no path.");
            }
            if (changed.contains(path) && path.endsWith("/")) {
                throw new IllegalArgumentException(shown + " is a folder with a repository of its own. It cannot go"
                        + " into a commit from here.");
            }
            if (path.length() > MAX_PATH_CHARS || path.startsWith("/") || path.contains("\\")
                    || path.chars().anyMatch(c -> c < ' ' || c == 0x7f)) {
                throw new IllegalArgumentException(shown + " is not a path inside the repository.");
            }
            for (String part : path.split("/", -1)) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                    throw new IllegalArgumentException(shown + " is not a path inside the repository.");
                }
                if (part.equalsIgnoreCase(".git")) {
                    throw new IllegalArgumentException(shown + " is inside git's own folder, which is never committed.");
                }
            }
            if (!changed.contains(path)) {
                throw new IllegalArgumentException(shown + " is not changed, so there is nothing of it to commit."
                        + " Refresh the list of changes.");
            }
            files.add(path);
            if (files.size() > MAX_FILES) {
                throw new IllegalArgumentException("That is more files than one commit from here takes (" + MAX_FILES
                        + "). Commit them in Terminal.");
            }
        }
        return List.copyOf(files);
    }

    // ── push ─────────────────────────────────────────────────────────────────

    /**
     * Pushes the checked-out branch to origin, when it is a branch the app made for a pull request.
     * Never forced, and never any other branch.
     *
     * @return never an error: what was refused, or what git said, is in the answer. After a push
     *         that worked the plan carries the address where the pull request is created.
     */
    public Mono<PullRequestStep> push(String name) {
        return Mono.fromCallable(() -> pushNow(name)).subscribeOn(Schedulers.boundedElastic());
    }

    private PullRequestStep pushNow(String name) {
        Found found = find(name);
        if (found.problem() != null) {
            return refused(PullRequestPlan.unknown(found.shown(), found.problem()), found.problem());
        }
        synchronized (workspace.lockFor(found.folder())) {
            try {
                return pushLocked(found);
            } catch (IllegalStateException e) {
                return new PullRequestStep(planOf(found), false, e.getMessage(), printed(e));
            } catch (RuntimeException e) {
                log.warn("a push from {} failed", found.folder(), e);
                return refused(planOf(found), "The push from " + found.shown() + " could not be made. Try again.");
            }
        }
    }

    private PullRequestStep pushLocked(Found found) {
        String name = found.shown();
        Path folder = found.folder();
        State state = read(found);
        PullRequestPlan plan = state.plan();
        if (plan.problem() != null) {
            return refused(plan, plan.problem());
        }
        String branch = state.branch();
        if (!plan.ownBranch() || branch.equals(plan.base())) {
            return refused(plan, name + " is on " + branch + ", which was not made here for a pull request, so it is"
                    + " not pushed from here. Commit the changes to a new branch first.");
        }
        if (!plan.pushed() && plan.unpushed() == 0) {
            return refused(plan, "There is no commit on " + branch + " yet that " + plan.base()
                    + " does not have. Commit first, then push.");
        }
        String where = plan.remote().host() == null ? "origin" : plan.remote().host();
        log.info("pushing {} from {} to {}", branch, folder, where);
        // the branch by its full name on both sides: no setting of the person's can send it elsewhere
        ProcessRunner.Output pushed = run(folder, PUSH_TIMEOUT, "push", "-u", "origin",
                "refs/heads/" + branch + ":refs/heads/" + branch);
        if (!pushed.succeeded()) {
            log.info("the push of {} from {} failed: {}", branch, folder, WorkspaceUseCase.brief(pushed));
            String output = said(pushed);
            return new PullRequestStep(planOf(found), false, pushFailure(state, where, pushed, output), output);
        }
        // the server says where a request is opened, and with that which kind of server it is
        HostKind kind = PullRequestAddress.kindPrinted(pushed.stderr() + "\n" + pushed.stdout());
        if (kind != HostKind.UNKNOWN && kind != state.notes().hostKind() && plan.remote().web() != null) {
            ProcessRunner.Output noted = run(folder, WorkspaceUseCase.QUICK, "config", OwnBranch.KIND_KEY, kind.word());
            if (!noted.succeeded()) {
                log.debug("could not note the kind of server for {}: {}", folder, WorkspaceUseCase.brief(noted));
            }
        }
        return new PullRequestStep(planOf(found), true, null, null);
    }

    /** A push that failed, as a sentence. git's own lines are not in it: they go beside it. */
    private static String pushFailure(State state, String where, ProcessRunner.Output output, String shownOutput) {
        String branch = state.branch();
        if (output.timedOut()) {
            return "Pushing " + branch + " took longer than " + PUSH_TIMEOUT.toMinutes()
                    + " minutes and was stopped. Check the network or VPN, then push again.";
        }
        String said = output.stderr() + "\n" + output.stdout();
        String shownUrl = RepoRef.withoutCredentials(state.origin());
        if (WorkspaceUseCase.UNREACHABLE.matcher(said).find()) {
            return "Could not reach " + where + ". Check the network or VPN, then push again.";
        }
        if (SERVER_IS_AHEAD.matcher(said).find()) {
            return "The branch " + branch + " on " + where + " has commits this Mac does not have, so git refused."
                    + " Nothing was overwritten. In Terminal, in the repository's folder, run: git pull --rebase origin "
                    + branch + " and then push again.";
        }
        if (SERVER_SAID_NO.matcher(said).find()) {
            return where + " refused the push: a rule or a check on the server said no." + below(shownOutput);
        }
        if (MAY_NOT_PUSH.matcher(said).find()) {
            return "Your login on " + where + " may not push to this repository. Ask for write access to it, then push again.";
        }
        if (WorkspaceUseCase.NO_LOGIN.matcher(said).find()) {
            return "git has no working login for " + where + ". In Terminal, run: git ls-remote " + shownUrl
                    + " and sign in once, then push again.";
        }
        if (WorkspaceUseCase.NOT_FOUND.matcher(said).find()) {
            return "No repository was found at " + shownUrl + ", or this login may not see it.";
        }
        return "git could not push " + branch + "." + below(shownOutput);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static PullRequestStep refused(PullRequestPlan plan, String problem) {
        return new PullRequestStep(plan, false, problem, null);
    }

    /** A question to git that changes nothing and takes no lock. */
    private ProcessRunner.Output ask(Path folder, String... args) {
        List<String> command = new ArrayList<>(WorkspaceChanges.QUIETLY);
        command.addAll(List.of(args));
        return run(folder, WorkspaceUseCase.QUICK, command.toArray(String[]::new));
    }

    private ProcessRunner.Output run(Path folder, Duration timeout, String... args) {
        try {
            ProcessRunner.Output output = git.run(folder, List.of(args), timeout).block(timeout.plusSeconds(10));
            if (output == null) {
                throw new Stopped("git gave no answer. Try again.", null);
            }
            return output;
        } catch (Stopped e) {
            throw e;
        } catch (RuntimeException e) {
            // why is for the log; the person is told what to do
            log.warn("git {} could not be run in {}", Arrays.stream(args)
                    .filter(arg -> !arg.startsWith("-") && !arg.contains("=")).findFirst().orElse(""), folder, e);
            throw new Stopped("git could not be run just now. Try again.", null);
        }
    }

    /** git could not say where a repository stands: a sentence for the person, git's lines beside it. */
    private static Stopped unreadable(Found found, ProcessRunner.Output output) {
        String name = found.shown();
        if (output.timedOut()) {
            return new Stopped("git took longer than " + WorkspaceUseCase.QUICK.toSeconds() + " seconds in " + name
                    + " and was stopped. Try again in a moment.", null);
        }
        log.info("git could not read {}: {}", found.folder(), WorkspaceUseCase.brief(output));
        return new Stopped("git could not read " + name + ". In Terminal, in its folder, run: git status"
                + " and see what it says.", said(output));
    }

    /** The last lines git printed, line by line, without credentials; null when it printed nothing. */
    static String said(ProcessRunner.Output output) {
        if (output.timedOut()) {
            return null;
        }
        String text = (output.stderr().isBlank() ? output.stdout() : output.stderr()).strip();
        if (text.isEmpty()) {
            return null;
        }
        text = OutputRedactor.redact(text.replaceAll("(?i)(://)[^@/\\s]*@", "$1")).replace("\r\n", "\n").replace('\r', '\n');
        if (text.length() > MAX_OUTPUT_CHARS) {
            text = text.substring(text.length() - MAX_OUTPUT_CHARS);
            int line = text.indexOf('\n');
            text = "…" + (line >= 0 && line < text.length() - 1 ? text.substring(line) : text);
        }
        return text;
    }
}
