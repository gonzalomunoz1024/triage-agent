package com.triage.agent.workspace.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.adapters.outbound.ProcessGitCliAdapter;
import com.triage.agent.workspace.domain.Changes;
import com.triage.agent.workspace.domain.FileChange;
import com.triage.agent.workspace.domain.FileChange.Status;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoChanges;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;
import com.triage.agent.workspace.ports.outbound.GitCliPort;

import reactor.core.publisher.Mono;

/** Uses the real git against repositories in a temporary folder, so nothing leaves the machine. */
class WorkspaceChangesTest {

    @TempDir
    Path temp;

    private Path workspace;
    private Path repo;
    private WorkspaceChanges changes;

    @BeforeEach
    void setUp() throws Exception {
        workspace = Files.createDirectories(temp.resolve("workspace"));
        changes = new WorkspaceChanges(new FolderOnly(workspace), new ProcessGitCliAdapter(""));
        // a repository with one commit on main
        repo = Files.createDirectories(workspace.resolve("checkout"));
        git(repo, "init", "-q", "-b", "main");
        Files.createDirectories(repo.resolve("k8s"));
        Files.writeString(repo.resolve("k8s/values.yaml"), "name: demo\nreplicas: 1\nimage: acme/checkout\n");
        Files.writeString(repo.resolve("README.md"), "# checkout\n");
        commitAll(repo, "First commit");
    }

    // ── what kind of change ──────────────────────────────────────────────────

    @Test
    void showsAModifiedFileWithItsLines() throws Exception {
        Files.writeString(repo.resolve("k8s/values.yaml"), "name: demo\nreplicas: 2\nimage: acme/checkout\n");

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.name()).isEqualTo("checkout");
        assertThat(checkout.branch()).isEqualTo("main");
        assertThat(checkout.commit()).matches("[0-9a-f]{7}");
        assertThat(checkout.upstream()).isNull();
        assertThat(checkout.ahead()).isNull();
        assertThat(checkout.problem()).isNull();
        assertThat(checkout.truncated()).isFalse();
        assertThat(checkout.additions()).isEqualTo(1);
        assertThat(checkout.deletions()).isEqualTo(1);
        FileChange file = single(checkout);
        assertThat(file.path()).isEqualTo("k8s/values.yaml");
        assertThat(file.from()).isNull();
        assertThat(file.status()).isEqualTo(Status.MODIFIED);
        assertThat(file.additions()).isEqualTo(1);
        assertThat(file.deletions()).isEqualTo(1);
        assertThat(file.binary()).isFalse();
        assertThat(file.truncated()).isFalse();
        // the lines only, from the first @@: no "diff --git", no file names
        assertThat(file.diff()).isEqualTo("@@ -1,3 +1,3 @@\n name: demo\n-replicas: 1\n+replicas: 2\n image: acme/checkout\n");
    }

    @Test
    void showsAStagedNewFileAsAdded() throws Exception {
        Files.writeString(repo.resolve("notes.txt"), "one\ntwo\n");
        git(repo, "add", "notes.txt");

        FileChange file = single(only("checkout", true));

        assertThat(file.path()).isEqualTo("notes.txt");
        assertThat(file.status()).isEqualTo(Status.ADDED);
        assertThat(file.additions()).isEqualTo(2);
        assertThat(file.deletions()).isZero();
        assertThat(file.diff()).isEqualTo("@@ -0,0 +1,2 @@\n+one\n+two\n");
    }

    @Test
    void showsADeletedFile() throws Exception {
        Files.delete(repo.resolve("README.md"));

        FileChange file = single(only("checkout", true));

        assertThat(file.path()).isEqualTo("README.md");
        assertThat(file.status()).isEqualTo(Status.DELETED);
        assertThat(file.additions()).isZero();
        assertThat(file.deletions()).isEqualTo(1);
        assertThat(file.diff()).isEqualTo("@@ -1 +0,0 @@\n-# checkout\n");
    }

    @Test
    void showsARenamedFileWithWhereItCameFrom() throws Exception {
        git(repo, "mv", "k8s/values.yaml", "k8s/values-prod.yaml");

        FileChange file = single(only("checkout", true));

        assertThat(file.path()).isEqualTo("k8s/values-prod.yaml");
        assertThat(file.from()).isEqualTo("k8s/values.yaml");
        assertThat(file.status()).isEqualTo(Status.RENAMED);
        assertThat(file.additions()).isZero();
        assertThat(file.deletions()).isZero();
        // nothing inside it changed, so there are no lines to show
        assertThat(file.diff()).isNull();
        assertThat(file.truncated()).isFalse();
    }

    @Test
    void showsARenamedFileThatAlsoChanged() throws Exception {
        git(repo, "mv", "k8s/values.yaml", "k8s/values-prod.yaml");
        Files.writeString(repo.resolve("k8s/values-prod.yaml"), "name: demo\nreplicas: 3\nimage: acme/checkout\n");

        FileChange file = single(only("checkout", true));

        assertThat(file.status()).isEqualTo(Status.RENAMED);
        assertThat(file.from()).isEqualTo("k8s/values.yaml");
        assertThat(file.additions()).isEqualTo(1);
        assertThat(file.deletions()).isEqualTo(1);
        assertThat(file.diff()).startsWith("@@ -1,3 +1,3 @@\n").contains("-replicas: 1\n+replicas: 3\n");
    }

    @Test
    void showsAFileGitDoesNotTrackAsNothingButAddedLines() throws Exception {
        Files.writeString(repo.resolve("todo.txt"), "one\ntwo\nthree\n");

        RepoChanges checkout = only("checkout", true);

        FileChange file = single(checkout);
        assertThat(file.path()).isEqualTo("todo.txt");
        assertThat(file.status()).isEqualTo(Status.UNTRACKED);
        assertThat(file.additions()).isEqualTo(3);
        assertThat(file.deletions()).isZero();
        assertThat(file.binary()).isFalse();
        assertThat(file.diff()).isEqualTo("@@ -0,0 +1,3 @@\n+one\n+two\n+three\n");
        assertThat(checkout.additions()).isEqualTo(3);
        assertThat(checkout.deletions()).isZero();
    }

    @Test
    void saysAnUntrackedBinaryFileIsBinaryAndShowsNoLines() throws Exception {
        Files.write(repo.resolve("logo.bin"), new byte[] { 'P', 'N', 'G', 0, 1, 2, '\n', 3 });

        RepoChanges checkout = only("checkout", true);

        FileChange file = single(checkout);
        assertThat(file.status()).isEqualTo(Status.UNTRACKED);
        assertThat(file.binary()).isTrue();
        assertThat(file.additions()).isNull();
        assertThat(file.deletions()).isNull();
        assertThat(file.diff()).isNull();
        assertThat(file.truncated()).isFalse();
        assertThat(checkout.additions()).isZero();
    }

    @Test
    void saysATrackedBinaryFileIsBinary() throws Exception {
        Files.write(repo.resolve("logo.bin"), new byte[] { 'P', 'N', 'G', 0, 1, 2 });
        commitAll(repo, "Add a logo");
        Files.write(repo.resolve("logo.bin"), new byte[] { 'P', 'N', 'G', 0, 9, 9, 9 });

        FileChange file = single(only("checkout", true));

        assertThat(file.status()).isEqualTo(Status.MODIFIED);
        assertThat(file.binary()).isTrue();
        assertThat(file.additions()).isNull();
        assertThat(file.deletions()).isNull();
        assertThat(file.diff()).isNull();
    }

    @Test
    void listsAnUntrackedLinkWithoutFollowingIt() throws Exception {
        Path outside = Files.writeString(temp.resolve("outside.txt"), "not part of the repository\n");
        Files.createSymbolicLink(repo.resolve("link.txt"), outside);
        // a link to a folder outside is one entry too, and nothing under it is read
        Path away = Files.createDirectories(temp.resolve("away"));
        Files.writeString(away.resolve("inner.txt"), "not part of the repository either\n");
        Files.createSymbolicLink(repo.resolve("linked"), away);

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.files()).extracting(FileChange::path).containsExactly("link.txt", "linked");
        for (FileChange file : checkout.files()) {
            assertThat(file.status()).isEqualTo(Status.UNTRACKED);
            assertThat(file.diff()).isNull();
            assertThat(file.additions()).isNull();
            assertThat(file.deletions()).isNull();
            assertThat(file.binary()).isFalse();
        }
    }

    @Test
    void marksAFileWithNoNewlineAtItsEnd() throws Exception {
        Files.writeString(repo.resolve("todo.txt"), "one\ntwo");
        Files.writeString(repo.resolve("README.md"), "# checkout\nThe demo shop");

        RepoChanges checkout = only("checkout", true);

        FileChange tracked = file(checkout, "README.md");
        assertThat(tracked.additions()).isEqualTo(1);
        assertThat(tracked.diff()).isEqualTo("@@ -1 +1,2 @@\n # checkout\n+The demo shop\n\\ No newline at end of file\n");
        FileChange untracked = file(checkout, "todo.txt");
        assertThat(untracked.additions()).isEqualTo(2);
        assertThat(untracked.diff()).isEqualTo("@@ -0,0 +1,2 @@\n+one\n+two\n\\ No newline at end of file\n");
    }

    @Test
    void anEmptyUntrackedFileHasNoLines() throws Exception {
        Files.writeString(repo.resolve("empty.txt"), "");

        FileChange file = single(only("checkout", true));

        assertThat(file.additions()).isZero();
        assertThat(file.deletions()).isZero();
        assertThat(file.diff()).isNull();
        assertThat(file.truncated()).isFalse();
    }

    @Test
    void showsAStagedAndAnUnstagedChangeOfOneFileOnce() throws Exception {
        Files.writeString(repo.resolve("k8s/values.yaml"), "name: shop\nreplicas: 1\nimage: acme/checkout\n");
        git(repo, "add", "k8s/values.yaml");
        Files.writeString(repo.resolve("k8s/values.yaml"), "name: shop\nreplicas: 1\nimage: acme/checkout:2\n");

        RepoChanges checkout = only("checkout", true);

        FileChange file = single(checkout);
        assertThat(file.status()).isEqualTo(Status.MODIFIED);
        assertThat(file.additions()).isEqualTo(2);
        assertThat(file.deletions()).isEqualTo(2);
        assertThat(file.diff()).contains("-name: demo\n+name: shop\n").contains("-image: acme/checkout\n+image: acme/checkout:2\n");
        assertThat(checkout.additions()).isEqualTo(2);
    }

    @Test
    void aStagedChangeThatWasUndoneAgainIsNoChange() throws Exception {
        Files.writeString(repo.resolve("README.md"), "# shop\n");
        git(repo, "add", "README.md");
        Files.writeString(repo.resolve("README.md"), "# checkout\n");

        assertThat(only("checkout", true).files()).isEmpty();
    }

    @Test
    void showsAFileAMergeLeftUnsettledAsConflicted() throws Exception {
        git(repo, "checkout", "-q", "-b", "other");
        Files.writeString(repo.resolve("README.md"), "# checkout, theirs\n");
        commitAll(repo, "Theirs");
        git(repo, "checkout", "-q", "main");
        Files.writeString(repo.resolve("README.md"), "# checkout, ours\n");
        commitAll(repo, "Ours");
        ProcessRunner.Output merge = run(repo, "-c", "user.name=Test", "-c", "user.email=test@example.com", "merge", "other");
        assertThat(merge.succeeded()).isFalse();

        FileChange file = single(only("checkout", true));

        assertThat(file.path()).isEqualTo("README.md");
        assertThat(file.status()).isEqualTo(Status.CONFLICTED);
        assertThat(file.diff()).contains("+<<<<<<< HEAD\n").contains("+>>>>>>> other\n");
    }

    @Test
    void aChangeOfModeOnlyIsListedWithNoLines() throws Exception {
        Files.setPosixFilePermissions(repo.resolve("README.md"), PosixFilePermissions.fromString("rwxr-xr-x"));

        FileChange file = single(only("checkout", true));

        assertThat(file.status()).isEqualTo(Status.MODIFIED);
        assertThat(file.additions()).isZero();
        assertThat(file.deletions()).isZero();
        assertThat(file.diff()).isNull();
        assertThat(file.truncated()).isFalse();
    }

    @Test
    void aFileThatBecameALinkIsOneEntryWithBothHalves() throws Exception {
        Files.delete(repo.resolve("README.md"));
        Files.createSymbolicLink(repo.resolve("README.md"), Path.of("k8s/values.yaml"));

        FileChange file = single(only("checkout", true));

        assertThat(file.path()).isEqualTo("README.md");
        assertThat(file.status()).isEqualTo(Status.MODIFIED);
        assertThat(file.diff()).contains("-# checkout\n").contains("+k8s/values.yaml\n");
    }

    @Test
    void aFileTakenOutOfTheIndexAndStillThereIsListedOnce() throws Exception {
        git(repo, "rm", "-q", "--cached", "README.md");

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.files()).extracting(FileChange::path).containsExactly("README.md");
    }

    @Test
    void leavesIgnoredFilesOut() throws Exception {
        Files.writeString(repo.resolve(".gitignore"), "target/\n");
        commitAll(repo, "Ignore the build");
        Files.createDirectories(repo.resolve("target"));
        Files.writeString(repo.resolve("target/app.jar"), "built\n");
        Files.writeString(repo.resolve("kept.txt"), "kept\n");

        assertThat(only("checkout", true).files()).extracting(FileChange::path).containsExactly("kept.txt");
    }

    @Test
    void aFolderWithARepositoryOfItsOwnIsOneEntryWithNoLines() throws Exception {
        Path nested = Files.createDirectories(repo.resolve("vendor/lib"));
        git(nested, "init", "-q", "-b", "main");
        Files.writeString(nested.resolve("lib.txt"), "theirs\n");
        commitAll(nested, "Theirs");

        FileChange file = single(only("checkout", true));

        assertThat(file.path()).isEqualTo("vendor/lib/");
        assertThat(file.status()).isEqualTo(Status.UNTRACKED);
        assertThat(file.additions()).isNull();
        assertThat(file.diff()).isNull();
    }

    // ── names and order ──────────────────────────────────────────────────────

    @Test
    void listsFilesByPath() throws Exception {
        Files.writeString(repo.resolve("zeta.txt"), "z\n");
        Files.writeString(repo.resolve("alpha.txt"), "a\n");
        Files.createDirectories(repo.resolve("docs"));
        Files.writeString(repo.resolve("docs/beta.txt"), "b\n");
        Files.writeString(repo.resolve("k8s/values.yaml"), "name: demo\n");
        Files.writeString(repo.resolve("README.md"), "# shop\n");
        git(repo, "add", "zeta.txt");

        List<String> paths = only("checkout", true).files().stream().map(FileChange::path).toList();

        assertThat(paths).containsExactly("README.md", "alpha.txt", "docs/beta.txt", "k8s/values.yaml", "zeta.txt");
        assertThat(paths).isSorted();
    }

    @Test
    void keepsPathsWithSpacesAndOtherLettersAsTheyAre() throws Exception {
        Files.createDirectories(repo.resolve("docs"));
        Files.writeString(repo.resolve("docs/release notes.md"), "v1\n");
        // the shell names these files, byte by byte, so the test does not hang on how this JVM spells names
        String uebersicht = "docs/\\303\\274bersicht \\303\\261.md";
        String nihongo = "docs/\\346\\227\\245\\346\\234\\254 \\350\\252\\236.txt";
        shell(repo, "printf 'eins\\n' > \"$(printf '" + uebersicht + "')\"");
        commitAll(repo, "Docs");
        Files.writeString(repo.resolve("docs/release notes.md"), "v2\n");
        shell(repo, "printf 'zwei\\n' > \"$(printf '" + uebersicht + "')\"");
        shell(repo, "printf 'new\\n' > \"$(printf '" + nihongo + "')\" && git add docs");

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.files()).extracting(FileChange::path).containsExactly(
                "docs/release notes.md", "docs/übersicht ñ.md", "docs/日本 語.txt");
        assertThat(file(checkout, "docs/release notes.md").diff()).isEqualTo("@@ -1 +1 @@\n-v1\n+v2\n");
        assertThat(file(checkout, "docs/übersicht ñ.md").status()).isEqualTo(Status.MODIFIED);
        assertThat(file(checkout, "docs/übersicht ñ.md").diff()).isEqualTo("@@ -1 +1 @@\n-eins\n+zwei\n");
        assertThat(file(checkout, "docs/日本 語.txt").status()).isEqualTo(Status.ADDED);
        assertThat(file(checkout, "docs/日本 語.txt").diff()).isEqualTo("@@ -0,0 +1 @@\n+new\n");

        // the same with git's own setting for quoting such names turned on in the repository
        git(repo, "config", "core.quotePath", "true");
        assertThat(only("checkout", true)).isEqualTo(checkout);
    }

    @Test
    void readsAnUntrackedFileWithASpaceOrOtherLettersInItsName() throws Exception {
        Files.writeString(repo.resolve("new file.txt"), "neu\n");
        // where this JVM cannot spell such a name (a machine with no language set), it is listed without its lines
        boolean spells = spellsOtherLetters();
        shell(repo, "printf 'neu\\n' > \"$(printf 'neue datei \\303\\266.txt')\"");

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.files()).extracting(FileChange::path).containsExactly("neue datei ö.txt", "new file.txt");
        assertThat(file(checkout, "new file.txt").diff()).isEqualTo("@@ -0,0 +1 @@\n+neu\n");
        FileChange other = file(checkout, "neue datei ö.txt");
        assertThat(other.status()).isEqualTo(Status.UNTRACKED);
        assertThat(other.diff()).isEqualTo(spells ? "@@ -0,0 +1 @@\n+neu\n" : null);
        assertThat(other.additions()).isEqualTo(spells ? Integer.valueOf(1) : null);
    }

    @Test
    void findsTheLinesOfAFileWhoseNameGitHasToQuote() throws Exception {
        Files.writeString(repo.resolve("ta\tb \"q\".txt"), "one\n");
        Files.writeString(repo.resolve("a b"), "one\n");
        commitAll(repo, "Odd names");
        Files.writeString(repo.resolve("ta\tb \"q\".txt"), "two\n");
        Files.writeString(repo.resolve("a b"), "two\n");
        git(repo, "mv", "README.md", "READ\tME.md");

        RepoChanges checkout = only("checkout", true);

        assertThat(file(checkout, "ta\tb \"q\".txt").diff()).isEqualTo("@@ -1 +1 @@\n-one\n+two\n");
        assertThat(file(checkout, "a b").diff()).isEqualTo("@@ -1 +1 @@\n-one\n+two\n");
        FileChange moved = file(checkout, "READ\tME.md");
        assertThat(moved.status()).isEqualTo(Status.RENAMED);
        assertThat(moved.from()).isEqualTo("README.md");
    }

    @Test
    void answersInTheOrderAskedOncePerName() throws Exception {
        Path second = Files.createDirectories(workspace.resolve("acme-api"));
        git(second, "init", "-q", "-b", "main");
        Files.writeString(second.resolve("app.txt"), "one\n");
        commitAll(second, "First commit");
        Files.writeString(second.resolve("app.txt"), "two\n");

        Changes answer = changes.changes(Arrays.asList("checkout", "nope", " acme-api ", "CHECKOUT", "", null, "acme-api"), true)
                .block();

        assertThat(answer.repos()).extracting(RepoChanges::name).containsExactly("checkout", "nope", "acme-api");
        assertThat(answer.repos().get(0).problem()).isNull();
        assertThat(answer.repos().get(0).files()).isEmpty();
        assertThat(answer.repos().get(1).problem()).isEqualTo("There is no repository nope in the workspace folder.");
        assertThat(answer.repos().get(2).files()).extracting(FileChange::path).containsExactly("app.txt");
    }

    @Test
    void answersNothingWhenNoRepositoryIsNamed() {
        assertThat(changes.changes(List.of(), true).block().repos()).isEmpty();
        assertThat(changes.changes(null, true).block().repos()).isEmpty();
        assertThat(changes.changes(List.of(" ", ""), false).block().repos()).isEmpty();
    }

    @Test
    void looksAtNoMoreThanTwentyNames() {
        List<String> names = IntStream.range(0, 30).mapToObj(i -> "repo-" + i).toList();

        Changes answer = changes.changes(names, false).block();

        assertThat(answer.repos()).hasSize(WorkspaceChanges.MAX_REPOS);
        assertThat(answer.repos()).extracting(RepoChanges::name).startsWith("repo-0", "repo-1").endsWith("repo-19");
    }

    @Test
    void aNameThatIsNotThereIsAnsweredInWords() {
        RepoChanges nope = only("nope", true);

        assertThat(nope.name()).isEqualTo("nope");
        assertThat(nope.problem()).isEqualTo("There is no repository nope in the workspace folder.");
        assertThat(nope.files()).isEmpty();
        assertThat(nope.branch()).isNull();
        assertThat(nope.commit()).isNull();
        assertThat(nope.upstream()).isNull();
        assertThat(nope.ahead()).isNull();
        assertThat(nope.additions()).isZero();
        assertThat(nope.deletions()).isZero();
        assertThat(nope.truncated()).isFalse();
    }

    @Test
    void neverLeavesTheWorkspaceFolder() throws Exception {
        // a repository beside the workspace, with a change in it
        Path outside = Files.createDirectories(temp.resolve("outside"));
        git(outside, "init", "-q", "-b", "main");
        Files.writeString(outside.resolve("secret.txt"), "one\n");
        commitAll(outside, "First commit");
        Files.writeString(outside.resolve("secret.txt"), "two\n");
        Files.writeString(repo.resolve("README.md"), "# shop\n");
        // a folder in the workspace that is not a repository, and a hidden one that is
        Files.createDirectories(workspace.resolve("plain"));
        Path hidden = Files.createDirectories(workspace.resolve(".hidden"));
        git(hidden, "init", "-q", "-b", "main");

        List<String> names = List.of("../outside", "..", ".", "checkout/..", "checkout/../checkout", "./checkout",
                "checkout/k8s", outside.toString(), "..\\outside", "plain", ".hidden", "checkout/");
        Changes answer = changes.changes(names, true).block();

        assertThat(answer.repos()).hasSize(names.size());
        for (RepoChanges entry : answer.repos()) {
            assertThat(entry.problem()).as(entry.name())
                    .isEqualTo("There is no repository " + entry.name() + " in the workspace folder.");
            assertThat(entry.files()).as(entry.name()).isEmpty();
        }
        assertThat(answer.repos()).extracting(RepoChanges::name).containsExactlyElementsOf(names);
    }

    @Test
    void saysBackAStrangeNameSafely() {
        RepoChanges odd = only("no\u0007pe\n" + "x".repeat(300), false);

        assertThat(odd.name()).startsWith("no?pe?xxx").hasSizeLessThanOrEqualTo(WorkspaceChanges.MAX_NAME_CHARS + 1);
        assertThat(odd.problem()).startsWith("There is no repository no?pe?xxx").endsWith("in the workspace folder.");
    }

    // ── where the repository stands ──────────────────────────────────────────

    @Test
    void treatsEveryFileOfARepositoryWithNoCommitsAsNew() throws Exception {
        Path fresh = Files.createDirectories(workspace.resolve("demo"));
        git(fresh, "init", "-q", "-b", "main");
        Files.writeString(fresh.resolve("staged.txt"), "one\ntwo\n");
        git(fresh, "add", "staged.txt");
        Files.writeString(fresh.resolve("loose.txt"), "three\n");
        // staged, then deleted again: there is no file to show
        Files.writeString(fresh.resolve("gone.txt"), "four\n");
        git(fresh, "add", "gone.txt");
        Files.delete(fresh.resolve("gone.txt"));

        RepoChanges demo = only("demo", true);

        assertThat(demo.problem()).isNull();
        assertThat(demo.branch()).isEqualTo("main");
        assertThat(demo.commit()).isNull();
        assertThat(demo.upstream()).isNull();
        assertThat(demo.ahead()).isNull();
        assertThat(demo.files()).extracting(FileChange::path).containsExactly("loose.txt", "staged.txt");
        assertThat(file(demo, "loose.txt").status()).isEqualTo(Status.UNTRACKED);
        assertThat(file(demo, "loose.txt").diff()).isEqualTo("@@ -0,0 +1 @@\n+three\n");
        assertThat(file(demo, "staged.txt").status()).isEqualTo(Status.ADDED);
        assertThat(file(demo, "staged.txt").additions()).isEqualTo(2);
        assertThat(file(demo, "staged.txt").diff()).isEqualTo("@@ -0,0 +1,2 @@\n+one\n+two\n");
        assertThat(demo.additions()).isEqualTo(3);

        RepoChanges counted = only("demo", false);
        assertThat(file(counted, "staged.txt").additions()).isEqualTo(2);
        assertThat(file(counted, "staged.txt").diff()).isNull();
    }

    @Test
    void saysNoBranchWhenACommitIsCheckedOutByItself() throws Exception {
        git(repo, "checkout", "-q", "--detach");
        Files.writeString(repo.resolve("README.md"), "# shop\n");

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.branch()).isNull();
        assertThat(checkout.commit()).matches("[0-9a-f]{7}");
        assertThat(checkout.files()).hasSize(1);
    }

    @Test
    void saysTheUpstreamAndHowFarAheadOfIt() throws Exception {
        Path clone = workspace.resolve("checkout-copy");
        git(workspace, "clone", "-q", repo.toString(), "checkout-copy");

        RepoChanges fresh = only("checkout-copy", true);
        assertThat(fresh.upstream()).isEqualTo("origin/main");
        assertThat(fresh.ahead()).isZero();
        assertThat(fresh.files()).isEmpty();

        Files.writeString(clone.resolve("README.md"), "# shop\n");
        commitAll(clone, "Rename");
        Files.writeString(clone.resolve("more.txt"), "more\n");
        commitAll(clone, "More");

        RepoChanges ahead = only("checkout-copy", true);
        assertThat(ahead.upstream()).isEqualTo("origin/main");
        assertThat(ahead.ahead()).isEqualTo(2);
        // committed work is not a change against the last commit
        assertThat(ahead.files()).isEmpty();
    }

    // ── limits ───────────────────────────────────────────────────────────────

    @Test
    void cutsALongDiffAtTwoThousandLines() throws Exception {
        String before = IntStream.range(0, 3_000).mapToObj(i -> "old " + i).collect(Collectors.joining("\n", "", "\n"));
        Files.writeString(repo.resolve("big.txt"), before);
        commitAll(repo, "A long file");
        Files.writeString(repo.resolve("big.txt"), before.replace("old", "new"));
        Files.writeString(repo.resolve("long.txt"), before);

        RepoChanges checkout = only("checkout", true);

        FileChange tracked = file(checkout, "big.txt");
        assertThat(tracked.truncated()).isTrue();
        assertThat(tracked.diff().lines().count()).isEqualTo(WorkspaceChanges.MAX_DIFF_LINES);
        assertThat(tracked.diff()).startsWith("@@ -1,3000 +1,3000 @@\n-old 0\n").endsWith("\n");
        // the counts are of the whole change, not of the part that is shown
        assertThat(tracked.additions()).isEqualTo(3_000);
        assertThat(tracked.deletions()).isEqualTo(3_000);
        FileChange untracked = file(checkout, "long.txt");
        assertThat(untracked.truncated()).isTrue();
        assertThat(untracked.diff().lines().count()).isEqualTo(WorkspaceChanges.MAX_DIFF_LINES);
        assertThat(untracked.diff()).startsWith("@@ -0,0 +1,3000 @@\n+old 0\n").endsWith("+old 1998\n");
        assertThat(untracked.additions()).isEqualTo(3_000);
        assertThat(checkout.additions()).isEqualTo(6_000);
        assertThat(checkout.truncated()).isFalse();
    }

    @Test
    void cutsADiffOfVeryLongLinesAtALineEnd() throws Exception {
        String line = "x".repeat(999) + "\n";
        Files.writeString(repo.resolve("wide.txt"), line.repeat(190));
        commitAll(repo, "A wide file");
        Files.writeString(repo.resolve("wide.txt"), line.replace('x', 'y').repeat(190));

        FileChange file = single(only("checkout", true));

        assertThat(file.truncated()).isTrue();
        assertThat(file.diff().length()).isLessThanOrEqualTo(WorkspaceChanges.MAX_DIFF_CHARS).isGreaterThan(190_000);
        // whole lines only: the last one that is shown ends where it ended in the file
        assertThat(file.diff()).endsWith("y\n");
        assertThat(file.diff().lines().skip(1)).allSatisfy(shown -> assertThat(shown).hasSize(1_000));
    }

    @Test
    void readsOnlyTheStartOfAVeryLargeUntrackedFile() throws Exception {
        // well over the limit, in short lines
        String content = "a line of a log\n".repeat(20_000);
        Files.writeString(repo.resolve("huge.log"), content);

        FileChange shown = single(only("checkout", true));
        assertThat(shown.status()).isEqualTo(Status.UNTRACKED);
        assertThat(shown.binary()).isFalse();
        assertThat(shown.truncated()).isTrue();
        // how many lines it has is not known without reading all of it
        assertThat(shown.additions()).isNull();
        assertThat(shown.deletions()).isNull();
        assertThat(shown.diff()).startsWith("@@ -0,0 +1,").endsWith("+a line of a log\n");
        assertThat(shown.diff().lines().count()).isEqualTo(WorkspaceChanges.MAX_DIFF_LINES);

        FileChange counted = single(only("checkout", false));
        assertThat(counted.additions()).isNull();
        assertThat(counted.diff()).isNull();
        assertThat(counted.truncated()).isFalse();
    }

    @Test
    void keepsAnAnswerLightWhenAGreatDealChanged() throws Exception {
        // forty files, each changed in every line: more than git is listened to, and more than one answer may weigh
        String before = IntStream.range(0, 1_900).mapToObj(i -> "old line " + i + " " + "-".repeat(50))
                .collect(Collectors.joining("\n", "", "\n"));
        for (int i = 0; i < 40; i++) {
            Files.writeString(repo.resolve(String.format("part-%02d.txt", i)), before);
        }
        commitAll(repo, "Forty long files");
        for (int i = 0; i < 40; i++) {
            Files.writeString(repo.resolve(String.format("part-%02d.txt", i)), before.replace("old", "new"));
        }
        for (int i = 0; i < 20; i++) {
            Files.writeString(repo.resolve(String.format("zz-loose-%02d.txt", i)), before);
        }

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.problem()).isNull();
        assertThat(checkout.files()).hasSize(60);
        // every file is listed with its counts, whether or not its lines are given
        assertThat(checkout.files().subList(0, 40)).allSatisfy(file -> {
            assertThat(file.status()).isEqualTo(Status.MODIFIED);
            assertThat(file.additions()).isEqualTo(1_900);
            assertThat(file.deletions()).isEqualTo(1_900);
            assertThat(file.truncated()).isTrue();
        });
        assertThat(checkout.files().subList(40, 60)).allSatisfy(file -> {
            assertThat(file.status()).isEqualTo(Status.UNTRACKED);
            assertThat(file.additions()).isEqualTo(1_900);
        });
        assertThat(checkout.files().get(0).diff()).startsWith("@@ -1,1900 +1,1900 @@\n-old line 0 ");
        // a file past the point where git was stopped listening to has no lines, and says they are missing
        assertThat(checkout.files().get(39).diff()).isNull();
        assertThat(checkout.files().get(39).truncated()).isTrue();
        assertThat(checkout.files()).allSatisfy(file -> {
            if (file.diff() != null) {
                assertThat(file.diff().length()).isLessThanOrEqualTo(WorkspaceChanges.MAX_DIFF_CHARS);
                assertThat(file.diff()).endsWith("\n");
            } else {
                assertThat(file.truncated()).isTrue();
            }
        });
        int weight = checkout.files().stream().mapToInt(file -> file.diff() == null ? 0 : file.diff().length()).sum();
        assertThat(weight).isLessThanOrEqualTo(WorkspaceChanges.MAX_REPO_DIFF_CHARS).isGreaterThan(1_000_000);
        // the last of the untracked files came after the answer was full
        assertThat(checkout.files().get(59).diff()).isNull();
        assertThat(checkout.additions()).isEqualTo(60 * 1_900);
        assertThat(checkout.truncated()).isFalse();
    }

    @Test
    void listsNoMoreThanThreeHundredFiles() throws Exception {
        for (int i = 0; i < 310; i++) {
            Files.writeString(repo.resolve(String.format("file-%03d.txt", i)), "line\n");
        }

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.truncated()).isTrue();
        assertThat(checkout.files()).hasSize(WorkspaceChanges.MAX_FILES);
        assertThat(checkout.files().get(0).path()).isEqualTo("file-000.txt");
        assertThat(checkout.files().get(299).path()).isEqualTo("file-299.txt");
        // the sums are of the files that are listed
        assertThat(checkout.additions()).isEqualTo(300);
    }

    @Test
    void leavesTheLinesOutWhenTheyAreNotAskedFor() throws Exception {
        Files.writeString(repo.resolve("k8s/values.yaml"), "name: demo\nreplicas: 2\nimage: acme/checkout\n");
        Files.writeString(repo.resolve("todo.txt"), "one\ntwo\nthree");
        Files.write(repo.resolve("logo.bin"), new byte[] { 1, 0, 2 });
        git(repo, "mv", "README.md", "READ.md");

        RepoChanges checkout = only("checkout", false);

        assertThat(checkout.files()).extracting(FileChange::path).containsExactly("READ.md", "k8s/values.yaml", "logo.bin", "todo.txt");
        assertThat(checkout.files()).allSatisfy(file -> {
            assertThat(file.diff()).isNull();
            assertThat(file.truncated()).isFalse();
        });
        assertThat(file(checkout, "READ.md").status()).isEqualTo(Status.RENAMED);
        assertThat(file(checkout, "READ.md").from()).isEqualTo("README.md");
        assertThat(file(checkout, "k8s/values.yaml").status()).isEqualTo(Status.MODIFIED);
        assertThat(file(checkout, "k8s/values.yaml").additions()).isEqualTo(1);
        assertThat(file(checkout, "k8s/values.yaml").deletions()).isEqualTo(1);
        assertThat(file(checkout, "todo.txt").additions()).isEqualTo(3);
        assertThat(file(checkout, "todo.txt").deletions()).isZero();
        assertThat(file(checkout, "logo.bin").binary()).isTrue();
        assertThat(file(checkout, "logo.bin").additions()).isNull();
        assertThat(checkout.additions()).isEqualTo(4);
        assertThat(checkout.deletions()).isEqualTo(1);
    }

    @Test
    void tellsAddedAndDeletedApartWithoutTheLines() throws Exception {
        Files.writeString(repo.resolve("new.txt"), "new\n");
        git(repo, "add", "new.txt");
        git(repo, "rm", "-q", "k8s/values.yaml");

        RepoChanges checkout = only("checkout", false);

        assertThat(file(checkout, "new.txt").status()).isEqualTo(Status.ADDED);
        assertThat(file(checkout, "k8s/values.yaml").status()).isEqualTo(Status.DELETED);
        assertThat(file(checkout, "k8s/values.yaml").deletions()).isEqualTo(3);
    }

    // ── when git cannot say ──────────────────────────────────────────────────

    @Test
    void oneRepositoryGitCannotReadDoesNotSpoilTheOthers() throws Exception {
        // looks like a repository to the folder list, and is none to git
        Path broken = Files.createDirectories(workspace.resolve("broken"));
        Files.writeString(broken.resolve(".git"), "gitdir: /nowhere/at/all\n");
        Files.writeString(repo.resolve("README.md"), "# shop\n");

        Changes answer = changes.changes(List.of("broken", "checkout"), true).block();

        RepoChanges first = answer.repos().get(0);
        assertThat(first.name()).isEqualTo("broken");
        assertThat(first.problem()).startsWith("git could not say what changed in broken. git said: ");
        assertThat(first.files()).isEmpty();
        assertThat(first.branch()).isNull();
        RepoChanges second = answer.repos().get(1);
        assertThat(second.problem()).isNull();
        assertThat(second.files()).extracting(FileChange::path).containsExactly("README.md");
    }

    @Test
    void doesNotAnswerForARepositoryAboveTheFolder() throws Exception {
        // the workspace sits inside a repository, and a folder in it has a .git that is none
        git(temp, "init", "-q", "-b", "main");
        Files.writeString(temp.resolve("above.txt"), "above\n");
        Files.createDirectories(workspace.resolve("stray/.git"));
        Files.writeString(workspace.resolve("stray/inside.txt"), "inside\n");

        RepoChanges stray = only("stray", true);

        assertThat(stray.problem()).startsWith("stray is not a repository by itself");
        assertThat(stray.files()).isEmpty();
        assertThat(stray.branch()).isNull();
        // the real one beside it still answers for itself alone
        Files.writeString(repo.resolve("README.md"), "# shop\n");
        assertThat(only("checkout", true).files()).extracting(FileChange::path).containsExactly("README.md");
    }

    @Test
    void saysWhenGitIsNotInstalled() {
        WorkspaceChanges without = new WorkspaceChanges(new FolderOnly(workspace), new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return Optional.empty();
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                return Mono.error(new AssertionError("git must not be run"));
            }
        });

        Changes answer = without.changes(List.of("checkout", "nope"), true).block();

        assertThat(answer.repos().get(0).problem()).startsWith("git was not found on this Mac.");
        assertThat(answer.repos().get(0).files()).isEmpty();
        assertThat(answer.repos().get(1).problem()).isEqualTo("There is no repository nope in the workspace folder.");
    }

    @Test
    void saysWhenGitTookTooLong() {
        WorkspaceChanges slow = new WorkspaceChanges(new FolderOnly(workspace), new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return Optional.of("git");
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                return Mono.just(new ProcessRunner.Output(-1, "", "", true, false));
            }
        });

        RepoChanges checkout = slow.changes(List.of("checkout"), true).block().repos().get(0);

        assertThat(checkout.problem()).isEqualTo("git took longer than 20 seconds in checkout and was stopped. Try again in a moment.");
        assertThat(checkout.files()).isEmpty();
    }

    @Test
    void asksGitOnlyToReadAndNeverToTakeALock() throws Exception {
        List<List<String>> asked = new ArrayList<>();
        GitCliPort real = new ProcessGitCliAdapter("");
        WorkspaceChanges watched = new WorkspaceChanges(new FolderOnly(workspace), new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return real.binary();
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                asked.add(List.copyOf(args));
                assertThat(directory).isEqualTo(repo);
                return real.run(directory, args, timeout);
            }
        });
        Files.writeString(repo.resolve("README.md"), "# shop\n");
        Files.writeString(repo.resolve("todo.txt"), "one\n");
        // written again with what it held: git diff by itself would tidy the index over this
        Files.writeString(repo.resolve("k8s/values.yaml"), "name: demo\nreplicas: 1\nimage: acme/checkout\n");
        Files.setLastModifiedTime(repo.resolve("k8s/values.yaml"), FileTime.from(Instant.parse("2030-01-01T00:00:00Z")));
        byte[] index = Files.readAllBytes(repo.resolve(".git/index"));

        RepoChanges checkout = watched.changes(List.of("checkout"), true).block().repos().get(0);
        // the file that was only touched is no change
        assertThat(checkout.files()).extracting(FileChange::path).containsExactly("README.md", "todo.txt");
        // the folder, the list, the counts, the lines, and the notes about branches the app made
        assertThat(asked).hasSize(5);
        asked.clear();
        watched.changes(List.of("checkout"), false).block();

        // without the lines, the full diff is not run
        assertThat(asked).hasSize(4);
        assertThat(asked).noneMatch(args -> args.contains("--unified=3"));
        assertThat(asked).allSatisfy(args -> {
            assertThat(args.get(0)).isEqualTo("--no-optional-locks");
            assertThat(args).containsAnyOf("rev-parse", "status", "diff", "--get-regexp");
            assertThat(args).doesNotContain("add", "commit", "checkout", "switch", "push", "branch", "reset", "stash",
                    "update-index", "--unset", "--add");
        });
        // the settings are only read: asked for by a pattern, never given a value
        assertThat(asked).filteredOn(args -> args.contains("config"))
                .allSatisfy(args -> assertThat(args.subList(args.indexOf("config"), args.size()))
                        .startsWith("config", "-z", "--get-regexp").hasSize(4));
        byte[] settings = Files.readAllBytes(repo.resolve(".git/config"));
        watched.changes(List.of("checkout"), true).block();
        assertThat(Files.readAllBytes(repo.resolve(".git/config"))).isEqualTo(settings);
        // the index is as it was, though two files are newer than it: nothing was refreshed or staged
        assertThat(Files.readAllBytes(repo.resolve(".git/index"))).isEqualTo(index);
        assertThat(Files.exists(repo.resolve(".git/index.lock"))).isFalse();
        ProcessRunner.Output status = run(repo, "status", "--porcelain");
        assertThat(status.stdout()).isEqualTo(" M README.md\n?? todo.txt\n");
    }

    @Test
    void isNotMisledByThePersonsOwnDiffSettings() throws Exception {
        git(repo, "config", "diff.noprefix", "true");
        git(repo, "config", "diff.mnemonicPrefix", "true");
        git(repo, "config", "color.ui", "always");
        git(repo, "config", "diff.external", "false");
        git(repo, "config", "core.quotePath", "true");
        git(repo, "config", "status.showUntrackedFiles", "no");
        git(repo, "config", "diff.renames", "false");
        Files.writeString(repo.resolve("k8s/values.yaml"), "name: demo\nreplicas: 2\nimage: acme/checkout\n");
        Files.writeString(repo.resolve("loose.txt"), "eins\n");
        git(repo, "mv", "README.md", "READ.md");

        RepoChanges checkout = only("checkout", true);

        assertThat(checkout.problem()).isNull();
        assertThat(checkout.files()).extracting(FileChange::path).containsExactly("READ.md", "k8s/values.yaml", "loose.txt");
        assertThat(file(checkout, "READ.md").status()).isEqualTo(Status.RENAMED);
        assertThat(file(checkout, "k8s/values.yaml").diff())
                .isEqualTo("@@ -1,3 +1,3 @@\n name: demo\n-replicas: 1\n+replicas: 2\n image: acme/checkout\n");
        assertThat(file(checkout, "loose.txt").diff()).isEqualTo("@@ -0,0 +1 @@\n+eins\n");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private RepoChanges only(String name, boolean diffs) {
        Changes answer = changes.changes(List.of(name), diffs).block();
        assertThat(answer.repos()).hasSize(1);
        return answer.repos().get(0);
    }

    private static FileChange single(RepoChanges repo) {
        assertThat(repo.problem()).isNull();
        assertThat(repo.files()).hasSize(1);
        return repo.files().get(0);
    }

    private static FileChange file(RepoChanges repo, String path) {
        return repo.files().stream().filter(file -> file.path().equals(path)).findFirst()
                .orElseThrow(() -> new AssertionError("no " + path + " in " + repo.files()));
    }

    private static void commitAll(Path repo, String message) throws Exception {
        git(repo, "add", "-A");
        git(repo, "-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-q", "-m", message);
    }

    private static void git(Path directory, String... args) throws Exception {
        ProcessRunner.Output output = run(directory, args);
        assertThat(output.succeeded()).as("git %s: %s", String.join(" ", args), output.stderr()).isTrue();
    }

    private static void shell(Path directory, String script) throws Exception {
        ProcessRunner.Output output = ProcessRunner.run(List.of("sh", "-c", script), directory, Map.of(), Duration.ofSeconds(30));
        assertThat(output.succeeded()).as("sh -c %s: %s", script, output.stderr()).isTrue();
    }

    /** Whether this JVM can name a file with letters outside ASCII; it cannot where no language is set. */
    private static boolean spellsOtherLetters() {
        try {
            Path.of("ö");
            return true;
        } catch (InvalidPathException e) {
            return false;
        }
    }

    private static ProcessRunner.Output run(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        return ProcessRunner.run(command, directory, Map.of(), Duration.ofSeconds(30));
    }

    /** A workspace that is only a folder: the changes ask for nothing else. */
    private record FolderOnly(Path directory) implements WorkspaceInboundPort {

        @Override
        public Mono<WorkspaceStatus> status() {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public RepoPlan plan(String reference) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Mono<RepoResult> use(String reference, String branch, boolean update) {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public Mono<RepoBranches> branches(String name, boolean refresh) {
            return Mono.error(new UnsupportedOperationException());
        }
    }
}
