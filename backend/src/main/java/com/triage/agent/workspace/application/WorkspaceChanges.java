package com.triage.agent.workspace.application;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.springframework.stereotype.Service;

import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.domain.Changes;
import com.triage.agent.workspace.domain.FileChange;
import com.triage.agent.workspace.domain.FileChange.Status;
import com.triage.agent.workspace.domain.RepoChanges;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;
import com.triage.agent.workspace.ports.outbound.GitCliPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Says what is different in a repository of the workspace right now, compared with its last
 * commit: what an agent, or the person, changed and has not committed. Staged and unstaged
 * changes count as one, files git does not track yet are listed too, and ignored files are not.
 *
 * <p>Nothing here writes to a repository. git is asked whether the folder is a repository of its
 * own, which files changed, how many lines, and which lines, and takes no lock for any of it, so
 * a command an agent runs at the same moment is not held up. A file git does not track is read by the app itself, never through a link and
 * never outside the repository's folder.
 *
 * <p>One repository that cannot be read does not spoil the answer for the others: it comes back
 * with a sentence saying why.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkspaceChanges {

    /** How many repositories one question may name; the rest are not looked at. */
    static final int MAX_REPOS = 20;
    /** How many changed files of one repository are listed. */
    static final int MAX_FILES = 300;
    /** How much of one file's changes is shown. */
    static final int MAX_DIFF_LINES = 2_000;
    static final int MAX_DIFF_CHARS = 200_000;
    /** How much of a file git does not track is read. */
    static final int MAX_UNTRACKED_BYTES = 200_000;
    /** A zero byte this early means the file is not text; git looks at the same stretch. */
    static final int BINARY_PROBE_BYTES = 8_000;
    /** How much one repository's changes may weigh in all, so one answer stays a size a page can take. */
    static final int MAX_REPO_DIFF_CHARS = 2_000_000;
    static final int MAX_NAME_CHARS = 100;

    /**
     * Before every command: take no lock, run no file-watching hook the repository's own settings
     * might name, and print paths as they are.
     */
    static final List<String> QUIETLY = List.of("--no-optional-locks", "-c", "core.fsmonitor=false",
            "-c", "core.quotePath=false");
    /**
     * For every diff. First, git must not tidy its index afterwards: left alone, {@code git diff}
     * rewrites the index when it meets a file that was only touched, whatever it was told about
     * locks, and a command an agent runs at that moment would find the index locked. Then the
     * person's own git settings must not change the shape of what the app reads.
     */
    private static final List<String> PLAINLY = List.of("-c", "diff.autoRefreshIndex=false",
            "-c", "diff.noprefix=false", "-c", "diff.mnemonicPrefix=false",
            "-c", "diff.suppressBlankEmpty=false", "-c", "diff.submodule=short");

    static final String NO_GIT =
            "git was not found on this Mac. In Terminal, run xcode-select --install, then reload this page.";

    private final WorkspaceInboundPort workspace;
    private final GitCliPort git;

    /**
     * @param names folder names of repositories in the workspace; a name that is not one comes
     *              back with a sentence saying so
     * @param diffs also give the changed lines of each file, not only how many there are
     * @return one entry per distinct name, in the order asked; never an error
     */
    public Mono<Changes> changes(List<String> names, boolean diffs) {
        return Mono.fromCallable(() -> changesNow(names, diffs)).subscribeOn(Schedulers.boundedElastic());
    }

    private Changes changesNow(List<String> names, boolean diffs) {
        List<String> asked = asked(names);
        if (asked.isEmpty()) {
            return new Changes(List.of());
        }
        List<Path> folders;
        String trouble = null;
        try {
            folders = WorkspaceUseCase.repoFolders(workspace.directory());
        } catch (IllegalStateException e) {
            folders = List.of();
            trouble = e.getMessage();
        }
        boolean noGit = git.binary().isEmpty();
        List<RepoChanges> repos = new ArrayList<>();
        for (String wanted : asked) {
            // the same lookup the branch list uses: only a folder that is listed can be named
            Path folder = folders.stream()
                    .filter(candidate -> candidate.getFileName().toString().equalsIgnoreCase(wanted))
                    .findFirst().orElse(null);
            if (folder == null) {
                repos.add(RepoChanges.unknown(shown(wanted), trouble != null ? trouble
                        : "There is no repository " + shown(wanted) + " in the workspace folder."));
                continue;
            }
            // the entry carries the name as it was asked for, so whoever asked finds the answer by it
            String name = shown(wanted);
            if (noGit) {
                repos.add(RepoChanges.unknown(name, NO_GIT));
                continue;
            }
            try {
                repos.add(of(name, folder, diffs));
            } catch (IllegalStateException e) {
                log.debug("could not say what changed in {}", folder, e);
                repos.add(RepoChanges.unknown(name, e.getMessage()));
            } catch (RuntimeException e) {
                log.warn("reading the changes in {} failed", folder, e);
                repos.add(RepoChanges.unknown(name, "The changes in " + name + " could not be read. Try again."));
            }
        }
        return new Changes(List.copyOf(repos));
    }

    /** The names to look at: trimmed, each once whatever its case, and no more than the limit. */
    private static List<String> asked(List<String> names) {
        Map<String, String> distinct = new LinkedHashMap<>();
        for (String name : names == null ? List.<String>of() : names) {
            String wanted = name == null ? "" : name.strip();
            if (wanted.isEmpty()) {
                continue;
            }
            distinct.putIfAbsent(wanted.toLowerCase(Locale.ROOT), wanted);
            if (distinct.size() == MAX_REPOS) {
                break;
            }
        }
        return List.copyOf(distinct.values());
    }

    /** A name that was asked for, safe to say back: no control characters, not endlessly long. */
    static String shown(String name) {
        String clean = name.replaceAll("\\p{Cntrl}", "?");
        return clean.length() <= MAX_NAME_CHARS ? clean : clean.substring(0, MAX_NAME_CHARS) + "…";
    }

    // ── one repository ───────────────────────────────────────────────────────

    /** A changed file before its lines are read: what git said about it. */
    private record Draft(String path, String from, Status status, Integer additions, Integer deletions, boolean binary,
            boolean tracked) {
    }

    private RepoChanges of(String name, Path folder, boolean diffs) {
        // a folder whose .git is not a repository makes git look in the folders above it, and what
        // it finds there is not this repository: git says how far up it went, which must be nowhere
        ProcessRunner.Output root = run(folder, List.of(), "rev-parse", "--show-cdup");
        if (!root.succeeded()) {
            throw new IllegalStateException(failure(name, root));
        }
        if (!root.stdout().isBlank()) {
            throw new IllegalStateException(name + " is not a repository by itself: git finds none in it,"
                    + " only one in a folder above it. Clone it again, or take the folder out of the workspace.");
        }
        ProcessRunner.Output listed = run(folder, List.of(), "status", "--porcelain=v2", "--branch", "-z",
                "--untracked-files=all");
        if (!listed.succeeded()) {
            throw new IllegalStateException(failure(name, listed));
        }
        Listing listing = Listing.parse(listed.stdout(), listed.truncated());

        // by path, which is also the order they are shown in
        Map<String, Draft> drafts = new TreeMap<>();
        Map<String, Patch> patches = Map.of();
        boolean cut = listing.cut();
        boolean patchCut = false;
        if (!listing.initial()) {
            ProcessRunner.Output counted = run(folder, PLAINLY, "diff", "HEAD", "--numstat", "-z", "-M",
                    "--no-ext-diff", "--no-textconv");
            if (!counted.succeeded()) {
                throw new IllegalStateException(failure(name, counted));
            }
            cut |= counted.truncated();
            if (diffs) {
                ProcessRunner.Output shown = run(folder, PLAINLY, "diff", "HEAD", "--no-color", "--no-ext-diff",
                        "--no-textconv", "-M", "--unified=3", "--src-prefix=a/", "--dst-prefix=b/");
                if (!shown.succeeded()) {
                    throw new IllegalStateException(failure(name, shown));
                }
                patches = Patch.parse(shown.stdout(), shown.truncated());
                patchCut = shown.truncated();
            }
            // what differs from the last commit among the files git tracks is exactly what the
            // count lists; the status letters say whether a file is new or gone
            Map<String, Entry> byPath = new HashMap<>();
            Set<String> movedFrom = new HashSet<>();
            for (Entry entry : listing.entries()) {
                if (entry.kind() != '?') {
                    byPath.putIfAbsent(entry.path(), entry);
                    if (entry.orig() != null) {
                        movedFrom.add(entry.orig());
                    }
                }
            }
            for (Count count : Count.parse(counted.stdout())) {
                Entry entry = byPath.get(count.path());
                Status status;
                if (entry != null && entry.kind() == 'u') {
                    status = Status.CONFLICTED;
                } else if (count.from() != null) {
                    status = Status.RENAMED;
                } else if (entry != null) {
                    status = entry.isNew() ? Status.ADDED : entry.isGone() ? Status.DELETED : Status.MODIFIED;
                } else {
                    status = movedFrom.contains(count.path()) ? Status.DELETED : Status.MODIFIED;
                }
                drafts.putIfAbsent(count.path(), new Draft(count.path(), count.from(), status, count.additions(),
                        count.deletions(), count.additions() == null, true));
            }
        }
        for (Entry entry : listing.entries()) {
            if (entry.kind() == '?') {
                drafts.putIfAbsent(entry.path(), new Draft(entry.path(), null, Status.UNTRACKED, null, null, false, false));
            } else if (listing.initial()) {
                // nothing was ever committed, so there is nothing to compare with: every file is new
                if (entry.y() != 'D') {
                    drafts.putIfAbsent(entry.path(), new Draft(entry.path(), null, Status.ADDED, null, null, false, false));
                }
            } else if (entry.kind() == 'u') {
                // both sides deleted it: no line differs from the last commit, yet it waits to be settled
                drafts.putIfAbsent(entry.path(), new Draft(entry.path(), null, Status.CONFLICTED, 0, 0, false, true));
            }
        }

        List<FileChange> files = new ArrayList<>();
        int additions = 0;
        int deletions = 0;
        int room = MAX_REPO_DIFF_CHARS;
        for (Draft draft : drafts.values()) {
            if (files.size() == MAX_FILES) {
                cut = true;
                break;
            }
            Integer added = draft.additions();
            Integer removed = draft.deletions();
            boolean binary = draft.binary();
            String diff = null;
            boolean cutShort = false;
            if (!draft.tracked()) {
                // once the answer is as heavy as it may get, the lines of further files are left out
                boolean wanted = diffs && room > 0;
                Read read = worktree(folder, draft.path(), wanted);
                added = read.additions();
                removed = read.deletions();
                binary = read.binary();
                diff = read.diff();
                cutShort = wanted ? read.truncated() : diffs && read.lines();
            } else if (diffs && !binary) {
                Patch patch = patches.get(draft.path());
                if (patch != null && patch.hunks.length() > 0) {
                    Cut shown = Cut.of(patch.hunks.toString());
                    diff = shown.text().isEmpty() ? null : shown.text();
                    cutShort = shown.truncated() || patch.partial;
                } else if (patchCut && patch == null && (positive(added) || positive(removed))) {
                    // git printed more than the app keeps, and this file's lines were past that
                    cutShort = true;
                }
            }
            if (diff != null) {
                if (diff.length() > room) {
                    diff = null;
                    cutShort = true;
                } else {
                    room -= diff.length();
                }
            }
            additions += added == null ? 0 : added;
            deletions += removed == null ? 0 : removed;
            files.add(new FileChange(draft.path(), draft.from(), draft.status(), added, removed, binary, diff, cutShort));
        }
        // two more questions, both reads: is this a branch the app made, and what would a push send
        OwnBranch.Git asking = args -> run(folder, List.of(), args);
        OwnBranch.Notes notes = OwnBranch.notes(asking);
        return new RepoChanges(name, listing.branch(), listing.commit(), listing.upstream(), listing.ahead(),
                List.copyOf(files), additions, deletions, cut,
                OwnBranch.unpushed(asking, notes, listing.branch(), listing.ahead()),
                notes.baseOf(listing.branch()) != null, null);
    }

    private static boolean positive(Integer count) {
        return count != null && count > 0;
    }

    private ProcessRunner.Output run(Path folder, List<String> settings, String... args) {
        List<String> command = new ArrayList<>(QUIETLY);
        command.addAll(settings);
        command.addAll(List.of(args));
        try {
            ProcessRunner.Output output = git.run(folder, command, WorkspaceUseCase.QUICK)
                    .block(WorkspaceUseCase.QUICK.plusSeconds(10));
            if (output == null) {
                throw new IllegalStateException("git gave no result.");
            }
            return output;
        } catch (IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalStateException("git could not be run: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    private static String failure(String name, ProcessRunner.Output output) {
        if (output.timedOut()) {
            return "git took longer than " + WorkspaceUseCase.QUICK.toSeconds() + " seconds in " + name
                    + " and was stopped. Try again in a moment.";
        }
        String said = WorkspaceUseCase.brief(output);
        return "git could not say what changed in " + name + (said.isEmpty() ? "." : ". git said: " + said);
    }

    // ── what git status says ─────────────────────────────────────────────────

    /**
     * One line of the status list.
     *
     * @param kind '1' a changed file, '2' a renamed one, 'u' one a merge left unsettled, '?' one git does not track
     * @param x    what is staged: a letter, or '.' for nothing
     * @param y    what is changed in the folder and not staged
     * @param orig the path a renamed file had
     */
    record Entry(char kind, char x, char y, String path, String orig) {

        /** Not in the last commit: added, or the new name of a file that was moved or copied. */
        boolean isNew() {
            return x == 'A' || y == 'A' || x == 'R' || x == 'C' || y == 'R' || y == 'C';
        }

        boolean isGone() {
            return x == 'D' || y == 'D';
        }
    }

    /**
     * @param initial nothing was ever committed here
     * @param cut     git listed more than the app keeps, so the end of the list is missing
     */
    record Listing(String branch, String commit, String upstream, Integer ahead, boolean initial,
            List<Entry> entries, boolean cut) {

        /** Reads {@code git status --porcelain=v2 --branch -z}: fields end with a zero byte, paths are as they are. */
        static Listing parse(String text, boolean cut) {
            String branch = null;
            String commit = null;
            String upstream = null;
            Integer ahead = null;
            boolean initial = false;
            List<Entry> entries = new ArrayList<>();
            String[] tokens = text.split("\u0000", -1);
            // what follows the last zero byte is empty, or half an entry when the list was cut
            int count = tokens.length - 1;
            for (int i = 0; i < count; i++) {
                String token = tokens[i];
                if (token.startsWith("# branch.oid ")) {
                    String id = token.substring("# branch.oid ".length()).strip();
                    initial = id.equals("(initial)");
                    commit = initial ? null : id.substring(0, Math.min(7, id.length()));
                } else if (token.startsWith("# branch.head ")) {
                    String head = token.substring("# branch.head ".length()).strip();
                    branch = head.equals("(detached)") ? null : head;
                } else if (token.startsWith("# branch.upstream ")) {
                    upstream = token.substring("# branch.upstream ".length()).strip();
                } else if (token.startsWith("# branch.ab ")) {
                    String[] parts = token.substring("# branch.ab ".length()).strip().split(" ");
                    try {
                        ahead = parts[0].startsWith("+") ? Integer.valueOf(parts[0].substring(1)) : null;
                    } catch (NumberFormatException e) {
                        ahead = null;
                    }
                } else if (token.startsWith("1 ")) {
                    String[] fields = token.split(" ", 9);
                    if (fields.length == 9 && fields[1].length() == 2) {
                        entries.add(new Entry('1', fields[1].charAt(0), fields[1].charAt(1), fields[8], null));
                    }
                } else if (token.startsWith("2 ")) {
                    String[] fields = token.split(" ", 10);
                    // the old path is the next field
                    String orig = i + 1 < count ? tokens[++i] : null;
                    if (fields.length == 10 && fields[1].length() == 2 && orig != null) {
                        entries.add(new Entry('2', fields[1].charAt(0), fields[1].charAt(1), fields[9], orig));
                    }
                } else if (token.startsWith("u ")) {
                    String[] fields = token.split(" ", 11);
                    if (fields.length == 11 && fields[1].length() == 2) {
                        entries.add(new Entry('u', fields[1].charAt(0), fields[1].charAt(1), fields[10], null));
                    }
                } else if (token.startsWith("? ")) {
                    entries.add(new Entry('?', '?', '?', token.substring(2), null));
                }
            }
            return new Listing(branch, commit, upstream, ahead, initial, entries, cut);
        }
    }

    // ── how many lines ───────────────────────────────────────────────────────

    /**
     * One file of {@code git diff --numstat -z}.
     *
     * @param from      the path it was renamed from, otherwise null
     * @param additions null for a binary file
     */
    private record Count(String path, String from, Integer additions, Integer deletions) {

        static List<Count> parse(String text) {
            List<Count> counts = new ArrayList<>();
            String[] tokens = text.split("\u0000", -1);
            // what follows the last zero byte is empty, or half an entry when the list was cut
            int count = tokens.length - 1;
            for (int i = 0; i < count; i++) {
                String[] fields = tokens[i].split("\t", 3);
                if (fields.length < 3) {
                    continue;
                }
                String path = fields[2];
                String from = null;
                if (path.isEmpty()) {
                    // a renamed file: the two paths follow, the old one first
                    if (i + 2 >= count) {
                        break;
                    }
                    from = tokens[++i];
                    path = tokens[++i];
                }
                counts.add(new Count(path, from, number(fields[0]), number(fields[1])));
            }
            return counts;
        }

        private static Integer number(String text) {
            try {
                return Integer.valueOf(text);
            } catch (NumberFormatException e) {
                // git writes a dash for a binary file
                return null;
            }
        }
    }

    // ── which lines ──────────────────────────────────────────────────────────

    /** The changed lines of one file, as git printed them. */
    private static final class Patch {
        final StringBuilder hunks = new StringBuilder();
        /** git's output ended inside it */
        boolean partial;

        /**
         * Splits what {@code git diff} printed into one piece per file, without the lines above the
         * first {@code @@}. A file that changed from a file into a link, or back, is printed in two
         * parts, which are kept together.
         */
        static Map<String, Patch> parse(String text, boolean cut) {
            Map<String, Patch> found = new HashMap<>();
            Section open = null;
            int at = 0;
            while (at < text.length()) {
                int end = text.indexOf('\n', at);
                if (end < 0) {
                    if (cut) {
                        // half a line: the output was cut here
                        break;
                    }
                    end = text.length();
                }
                String line = text.substring(at, end);
                at = end + 1;
                if (line.startsWith("diff --git ")) {
                    keep(open, found, false);
                    open = new Section(line);
                } else if (open == null) {
                    continue;
                } else if (!open.inHunks) {
                    if (line.startsWith("@@")) {
                        open.inHunks = true;
                        open.hunks.append(line).append('\n');
                    } else {
                        open.header(line);
                    }
                } else if (!line.isEmpty() && " +-\\@".indexOf(line.charAt(0)) < 0) {
                    // not a line of a diff, such as a note about an unsettled merge: the file ends here
                    keep(open, found, false);
                    open = null;
                } else {
                    open.hunks.append(line).append('\n');
                }
            }
            keep(open, found, cut);
            return found;
        }

        private static void keep(Section section, Map<String, Patch> found, boolean partial) {
            String path = section == null ? null : section.path();
            if (path == null) {
                return;
            }
            Patch patch = found.computeIfAbsent(path, key -> new Patch());
            patch.hunks.append(section.hunks);
            patch.partial |= partial;
        }
    }

    /** The part of a diff about one file, while it is read. */
    private static final class Section {
        private final String first;
        private String to;
        private String plus;
        private String minus;
        boolean inHunks;
        final StringBuilder hunks = new StringBuilder();

        Section(String first) {
            this.first = first;
        }

        void header(String line) {
            if (line.startsWith("rename to ")) {
                to = plain(line.substring("rename to ".length()), "");
            } else if (line.startsWith("+++ ")) {
                plus = plain(line.substring(4), "b/");
            } else if (line.startsWith("--- ")) {
                minus = plain(line.substring(4), "a/");
            }
        }

        /** The file this part is about, by its path now, or its old path when it is gone. */
        String path() {
            if (to != null) {
                return to;
            }
            if (plus != null) {
                return plus;
            }
            if (minus != null) {
                return minus;
            }
            // no line names the file by itself (a binary file, an empty one, a change of mode only):
            // the first line holds the same path twice
            String rest = first.substring("diff --git ".length());
            if (rest.startsWith("\"")) {
                int close = closingQuote(rest);
                return close < 0 ? null : plain(rest.substring(0, close + 1), "a/");
            }
            int length = (rest.length() - 5) / 2;
            boolean twice = rest.length() >= 5 && (rest.length() - 5) % 2 == 0 && rest.startsWith("a/")
                    && rest.startsWith(" b/", 2 + length) && rest.regionMatches(2, rest, 5 + length, length);
            return twice ? rest.substring(2, 2 + length) : null;
        }

        /** A path as git wrote it on a header line, without its a/ or b/; null for no file at all. */
        private static String plain(String written, String prefix) {
            String path;
            if (written.startsWith("\"")) {
                int close = closingQuote(written);
                if (close < 0) {
                    return null;
                }
                path = unquoted(written.substring(1, close));
            } else {
                // git puts a tab after a name with a space in it, for programs that read diffs
                path = written.endsWith("\t") ? written.substring(0, written.length() - 1) : written;
            }
            if (path.equals("/dev/null")) {
                return null;
            }
            return path.startsWith(prefix) ? path.substring(prefix.length()) : path;
        }

        private static int closingQuote(String text) {
            for (int i = 1; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    return i;
                }
            }
            return -1;
        }

        /** Undoes the quoting git uses for a path with a tab, a quote or another unusual character in it. */
        private static String unquoted(String text) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c != '\\' || i + 1 >= text.length()) {
                    byte[] plain = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                    if (Character.isHighSurrogate(c) && i + 1 < text.length()) {
                        plain = text.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
                        i++;
                    }
                    bytes.writeBytes(plain);
                    continue;
                }
                char next = text.charAt(++i);
                if (next >= '0' && next <= '7') {
                    int value = 0;
                    int digits = 0;
                    while (digits < 3 && i < text.length() && text.charAt(i) >= '0' && text.charAt(i) <= '7') {
                        value = value * 8 + (text.charAt(i) - '0');
                        i++;
                        digits++;
                    }
                    i--;
                    bytes.write(value);
                } else {
                    bytes.write(switch (next) {
                        case 'a' -> 7;
                        case 'b' -> '\b';
                        case 'f' -> '\f';
                        case 'n' -> '\n';
                        case 'r' -> '\r';
                        case 't' -> '\t';
                        case 'v' -> 11;
                        default -> next;
                    });
                }
            }
            return bytes.toString(StandardCharsets.UTF_8);
        }
    }

    /** A diff no longer than the limit: cut after a whole line when it was longer. */
    private record Cut(String text, boolean truncated) {

        static Cut of(String diff) {
            int lines = 0;
            int at = 0;
            while (at < diff.length()) {
                int end = diff.indexOf('\n', at);
                int next = end < 0 ? diff.length() : end + 1;
                if (lines == MAX_DIFF_LINES || next > MAX_DIFF_CHARS) {
                    // the line that says where a change is, with no line of the change, shows nothing
                    return new Cut(lines <= 1 ? "" : diff.substring(0, at), true);
                }
                lines++;
                at = next;
            }
            return new Cut(diff, false);
        }
    }

    // ── a file git does not track ────────────────────────────────────────────

    /** What the app read of a file itself. */
    /**
     * @param truncated the lines that are given are not all of them
     * @param lines     it is text and has lines to show
     */
    private record Read(Integer additions, Integer deletions, boolean binary, String diff, boolean truncated,
            boolean lines) {
        /** Not a file whose lines can be counted: a link, a folder, something that is gone again. */
        static final Read UNKNOWN = new Read(null, null, false, null, false, false);
        static final Read BINARY = new Read(null, null, true, null, false, false);
    }

    /**
     * A file that is not in the last commit, shown as nothing but added lines. A link is not
     * followed and nothing outside the repository's folder is opened.
     *
     * @param diffs give the lines too; without them a file over the limit is not read at all
     */
    private static Read worktree(Path repo, String relative, boolean diffs) {
        if (relative.endsWith("/")) {
            // a folder with a repository of its own, which git lists as one entry
            return Read.UNKNOWN;
        }
        try {
            Path file = repo.resolve(relative).normalize();
            if (!file.startsWith(repo) || Files.isSymbolicLink(file)
                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || !file.toRealPath().startsWith(repo.toRealPath())) {
                return Read.UNKNOWN;
            }
            long size = Files.size(file);
            boolean large = size > MAX_UNTRACKED_BYTES;
            int wanted = large ? (diffs ? MAX_UNTRACKED_BYTES : BINARY_PROBE_BYTES) : (int) size;
            byte[] bytes;
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                bytes = in.readNBytes(wanted);
            }
            for (int i = 0; i < Math.min(bytes.length, BINARY_PROBE_BYTES); i++) {
                if (bytes[i] == 0) {
                    return Read.BINARY;
                }
            }
            if (large && !diffs) {
                // text, and too much of it to count
                return new Read(null, null, false, null, false, true);
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            if (large) {
                // only whole lines of the part that was read
                text = text.substring(0, text.lastIndexOf('\n') + 1);
            }
            StringBuilder body = new StringBuilder();
            int lines = 0;
            int at = 0;
            while (at < text.length()) {
                int end = text.indexOf('\n', at);
                body.append('+').append(text, at, end < 0 ? text.length() : end).append('\n');
                lines++;
                if (end < 0) {
                    body.append("\\ No newline at end of file\n");
                    break;
                }
                at = end + 1;
            }
            // how many lines a file has is only known when all of it was read
            Integer additions = large ? null : Integer.valueOf(lines);
            Integer deletions = large ? null : Integer.valueOf(0);
            if (!diffs || lines == 0) {
                // a large file with no line end in the part that was read has lines, only none to give
                return new Read(additions, deletions, false, null, large && diffs, large || lines > 0);
            }
            // written the way git writes it, which leaves the count out when it is one
            Cut shown = Cut.of("@@ -0,0 +1" + (lines == 1 ? "" : "," + lines) + " @@\n" + body);
            return new Read(additions, deletions, false, shown.text().isEmpty() ? null : shown.text(),
                    large || shown.truncated(), true);
        } catch (IOException | RuntimeException e) {
            log.debug("could not read {} in {}", relative, repo, e);
            return Read.UNKNOWN;
        }
    }
}
