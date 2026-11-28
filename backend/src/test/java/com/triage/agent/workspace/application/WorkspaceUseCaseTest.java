package com.triage.agent.workspace.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.adapters.outbound.ProcessGitCliAdapter;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;

/** Uses the real git against repositories in a temporary folder, so nothing leaves the machine. */
class WorkspaceUseCaseTest {

    @TempDir
    Path temp;

    private Path remotes;
    private Path workspace;
    private WorkspaceUseCase useCase;

    @BeforeEach
    void setUp() throws Exception {
        remotes = Files.createDirectories(temp.resolve("remotes"));
        workspace = temp.resolve("workspace");
        useCase = newUseCase("");
        // the "server": a repository with two commits on main and a feature branch
        Path remote = Files.createDirectories(remotes.resolve("checkout"));
        git(remote, "init", "-q", "-b", "main");
        commit(remote, "README.md", "one\n", "First commit");
        commit(remote, "README.md", "two\n", "Second commit");
        git(remote, "branch", "feature");
    }

    private WorkspaceUseCase newUseCase(String gitBase) {
        return new WorkspaceUseCase(new ProcessGitCliAdapter(""), Clock.systemUTC(), workspace.toString(), gitBase,
                "github.com, Git.Example.com", 60, 30);
    }

    private String url(String name) {
        return "file://" + remotes.resolve(name);
    }

    @Test
    void createsTheWorkspaceFolderAndStartsEmpty() {
        WorkspaceStatus status = useCase.status().block();

        assertThat(Files.isDirectory(workspace)).isTrue();
        assertThat(status.directory()).isEqualTo(workspace.toString());
        assertThat(status.gitAvailable()).isTrue();
        assertThat(status.gitVersion()).matches("\\d+\\.\\d+.*");
        assertThat(status.repos()).isEmpty();
        assertThat(status.problem()).isNull();
        assertThat(status.gitBase()).isEqualTo("https://github.com");
        assertThat(status.trustedHosts()).containsExactly("github.com", "git.example.com");
    }

    @Test
    void clonesAMissingRepositoryThenReusesIt() throws Exception {
        RepoResult first = useCase.use(url("checkout"), null, false).block();

        assertThat(first.cloned()).isTrue();
        assertThat(first.ok()).isTrue();
        assertThat(first.notes()).singleElement().asString().startsWith("Cloned from file://");
        Repo repo = first.repo();
        assertThat(repo.name()).isEqualTo("checkout");
        assertThat(repo.path()).isEqualTo(workspace.resolve("checkout").toString());
        assertThat(repo.branch()).isEqualTo("main");
        assertThat(repo.subject()).isEqualTo("Second commit");
        assertThat(repo.commit()).hasSizeGreaterThanOrEqualTo(7);
        assertThat(repo.upstream()).isEqualTo("origin/main");
        assertThat(repo.behind()).isZero();
        assertThat(repo.dirty()).isFalse();
        assertThat(repo.host()).isEqualTo("local");
        assertThat(Files.readString(workspace.resolve("checkout/README.md"))).isEqualTo("two\n");

        // a file only this checkout has: it must still be there after the second request
        Files.writeString(workspace.resolve("checkout/notes.txt"), "mine\n");
        RepoResult second = useCase.use(url("checkout"), null, false).block();

        assertThat(second.cloned()).isFalse();
        assertThat(second.ok()).isTrue();
        assertThat(second.notes().get(0)).startsWith("Already in the workspace");
        assertThat(second.repo().changedFiles()).isEqualTo(1);
        assertThat(Files.readString(workspace.resolve("checkout/notes.txt"))).isEqualTo("mine\n");
        assertThat(leftovers()).isEmpty();
        assertThat(useCase.status().block().repos()).extracting(Repo::name).containsExactly("checkout");
    }

    @Test
    void aNameAloneFindsWhatIsThereAndClonesNothing() {
        useCase.use(url("checkout"), null, false).block();

        assertThat(useCase.use("CHECKOUT", null, false).block().repo().name()).isEqualTo("checkout");
        assertThatThrownBy(() -> useCase.use("pricing", null, false).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no repository named pricing")
                .hasMessageContaining("It holds: checkout.");
    }

    @Test
    void clonesStraightOntoABranch() {
        RepoResult result = useCase.use(url("checkout"), "feature", false).block();

        assertThat(result.repo().branch()).isEqualTo("feature");
        assertThat(result.repo().upstream()).isEqualTo("origin/feature");
    }

    @Test
    void switchesBranchOnlyWhenNothingIsUncommitted() throws Exception {
        useCase.use(url("checkout"), null, false).block();
        Path readme = workspace.resolve("checkout/README.md");
        Files.writeString(readme, "edited here\n");

        RepoResult refused = useCase.use("checkout", "feature", false).block();

        assertThat(refused.ok()).isFalse();
        assertThat(refused.repo().branch()).isEqualTo("main");
        assertThat(refused.notes()).anyMatch(note -> note.startsWith("Not switched to feature: there are uncommitted changes on main"));
        assertThat(Files.readString(readme)).isEqualTo("edited here\n");

        // a file git does not track is not in the way, and is still there afterwards
        Files.writeString(readme, "two\n");
        Files.writeString(workspace.resolve("checkout/notes.txt"), "mine\n");
        RepoResult switched = useCase.use("checkout", "feature", false).block();

        assertThat(switched.ok()).isTrue();
        assertThat(switched.repo().branch()).isEqualTo("feature");
        assertThat(switched.notes()).contains("Switched to feature.");
        assertThat(Files.readString(workspace.resolve("checkout/notes.txt"))).isEqualTo("mine\n");
    }

    @Test
    void listsBranchesNewestFirstAndSeesOnesAddedSince() throws Exception {
        useCase.use(url("checkout"), null, false).block();

        RepoBranches first = useCase.branches("Checkout", false).block();

        assertThat(first.repo()).isEqualTo("checkout");
        assertThat(first.current()).isEqualTo("main");
        assertThat(first.branches()).containsExactlyInAnyOrder("main", "feature");
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.note()).isNull();

        // a branch pushed after the clone, with the newest commit of all (git dates commits to the second)
        Thread.sleep(1_100);
        Path remote = remotes.resolve("checkout");
        git(remote, "checkout", "-q", "-b", "hotfix/probe");
        commit(remote, "probe.txt", "fix\n", "Raise the probe timeout");
        git(remote, "checkout", "-q", "main");

        // the clone fetched moments ago, so a plain listing does not go to the server again
        assertThat(useCase.branches("checkout", false).block().branches()).doesNotContain("hotfix/probe");
        RepoBranches refreshed = useCase.branches("checkout", true).block();
        assertThat(refreshed.branches()).startsWith("hotfix/probe").contains("main", "feature");

        // choosing it switches and brings its latest commit
        RepoResult chosen = useCase.use("checkout", "hotfix/probe", true).block();
        assertThat(chosen.ok()).isTrue();
        assertThat(chosen.repo().branch()).isEqualTo("hotfix/probe");
        assertThat(chosen.repo().subject()).isEqualTo("Raise the probe timeout");
        assertThat(useCase.branches("checkout", false).block().current()).isEqualTo("hotfix/probe");
    }

    @Test
    void choosingTheBranchYouAreOnStillPullsTheLatest() throws Exception {
        useCase.use(url("checkout"), null, false).block();
        commit(remotes.resolve("checkout"), "README.md", "three\n", "Third commit");

        RepoResult chosen = useCase.use("checkout", "main", true).block();

        assertThat(chosen.ok()).isTrue();
        assertThat(chosen.repo().subject()).isEqualTo("Third commit");
        assertThat(chosen.notes()).anyMatch(note -> note.startsWith("Fast-forwarded 1 commit"));
    }

    @Test
    void branchesOfARepositoryThatIsNotThereIsAnError() {
        assertThatThrownBy(() -> useCase.branches("nowhere", false).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no repository named");
    }

    @Test
    void aBranchThatDoesNotExistIsReportedAndNothingChanges() {
        useCase.use(url("checkout"), null, false).block();

        RepoResult result = useCase.use("checkout", "no-such-branch", false).block();

        assertThat(result.ok()).isFalse();
        assertThat(result.repo().branch()).isEqualTo("main");
        assertThat(result.notes()).anyMatch(note -> note.startsWith("Could not switch to no-such-branch"));
    }

    @Test
    void reportsNewCommitsAndOnlyFastForwardsWhenAsked() throws Exception {
        useCase.use(url("checkout"), null, false).block();
        commit(remotes.resolve("checkout"), "README.md", "three\n", "Third commit");
        Path readme = workspace.resolve("checkout/README.md");

        // a branch asked for makes it fetch, whatever the age of the last fetch
        RepoResult seen = useCase.use("checkout", "main", false).block();
        assertThat(seen.repo().behind()).isEqualTo(1);
        assertThat(seen.notes()).contains("Fetched from origin just now.",
                "1 commit behind origin/main. Ask for an update to fast-forward.");
        assertThat(Files.readString(readme)).isEqualTo("two\n");

        // an edit to the very file the new commit changes: git refuses, and the edit is kept
        Files.writeString(readme, "edited here\n");
        RepoResult held = useCase.use("checkout", null, true).block();
        assertThat(held.ok()).isFalse();
        assertThat(held.notes()).anyMatch(note -> note.startsWith("Not updated, 1 commit behind origin/main. git said:"));
        assertThat(held.repo().behind()).isEqualTo(1);
        assertThat(Files.readString(readme)).isEqualTo("edited here\n");

        // a file of the person's own that the new commit does not touch is no obstacle, and stays
        Files.writeString(readme, "two\n");
        Files.writeString(workspace.resolve("checkout/scratch.txt"), "work in progress\n");
        RepoResult updated = useCase.use("checkout", null, true).block();
        assertThat(updated.ok()).isTrue();
        assertThat(updated.notes()).contains("Fast-forwarded 1 commit to origin/main.");
        assertThat(updated.repo().behind()).isZero();
        assertThat(updated.repo().subject()).isEqualTo("Third commit");
        assertThat(updated.repo().changedFiles()).isEqualTo(1);
        assertThat(Files.readString(readme)).isEqualTo("three\n");
        assertThat(Files.readString(workspace.resolve("checkout/scratch.txt"))).isEqualTo("work in progress\n");
    }

    @Test
    void doesNotFetchAgainRightAfterAFetch() throws Exception {
        useCase.use(url("checkout"), null, false).block();
        useCase.use("checkout", null, true).block();

        RepoResult again = useCase.use("checkout", null, false).block();

        assertThat(again.notes()).noneMatch(note -> note.startsWith("Fetched"));
    }

    @Test
    void neverOverwritesAFolderThatHoldsSomethingElse() throws Exception {
        useCase.use(url("checkout"), null, false).block();
        // another repository that would land in the same folder
        Path other = Files.createDirectories(remotes.resolve("elsewhere/checkout"));
        git(other, "init", "-q", "-b", "main");
        commit(other, "OTHER.md", "other\n", "Other");

        assertThatThrownBy(() -> useCase.use("file://" + other, null, false).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already holds a different repository");
        assertThat(Files.exists(workspace.resolve("checkout/OTHER.md"))).isFalse();

        Files.createDirectories(workspace.resolve("plain"));
        Path plainRemote = Files.createDirectories(remotes.resolve("plain"));
        git(plainRemote, "init", "-q", "-b", "main");
        commit(plainRemote, "a.txt", "a\n", "A");
        assertThatThrownBy(() -> useCase.use(url("plain"), null, false).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("exists but is not a git repository");
    }

    @Test
    void aCloneThatFailsLeavesNothingBehind() throws Exception {
        assertThatThrownBy(() -> useCase.use(url("does-not-exist"), null, false).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does-not-exist");

        assertThat(Files.exists(workspace.resolve("does-not-exist"))).isFalse();
        assertThat(leftovers()).isEmpty();
        assertThat(useCase.status().block().repos()).isEmpty();
    }

    @Test
    void refusesReferencesAndBranchesThatAreNotOnes() {
        assertThatThrownBy(() -> useCase.use("--upload-pack=evil", null, false).block())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.use(url("checkout"), "--orphan", false).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("branch name");
        assertThatThrownBy(() -> useCase.use(url("checkout"), "a..b", false).block())
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(Files.exists(workspace.resolve("checkout"))).isFalse();
    }

    @Test
    void plansWithoutTouchingTheNetwork() {
        useCase.use(url("checkout"), null, false).block();

        assertThat(useCase.plan("checkout")).isEqualTo(new RepoPlan("checkout", true, null, true));
        assertThat(useCase.plan(url("checkout")).present()).isTrue();
        assertThat(useCase.plan("pricing")).isEqualTo(new RepoPlan("pricing", false, null, true));
        // owner/name goes to the base, and github.com is trusted by the setting
        assertThat(useCase.plan("acme/pricing")).isEqualTo(new RepoPlan("pricing", false, "github.com", true));
        assertThat(useCase.plan("git@git.example.com:acme/pricing.git").clonesFromNewHost()).isFalse();
        RepoPlan unknown = useCase.plan("https://git.attacker.example/x/secret-in-the-path.git");
        assertThat(unknown.host()).isEqualTo("git.attacker.example");
        assertThat(unknown.clonesFromNewHost()).isTrue();
        assertThat(useCase.plan(url("another")).clonesFromNewHost()).isFalse();
        assertThatThrownBy(() -> useCase.plan("-x")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void trustsAndPrefersTheServerTheWorkspaceAlreadyUses() throws Exception {
        useCase.use(url("checkout"), null, false).block();
        // point the clone at a company server, the way a real clone would be
        git(workspace.resolve("checkout"), "remote", "set-url", "origin", "git@git.corp.example:tap/checkout.git");

        WorkspaceStatus status = useCase.status().block();

        assertThat(status.repos().get(0).origin()).isEqualTo("git@git.corp.example:tap/checkout.git");
        assertThat(status.repos().get(0).host()).isEqualTo("git.corp.example");
        assertThat(status.trustedHosts()).contains("git.corp.example");
        assertThat(status.gitBase()).isEqualTo("git@git.corp.example");
        assertThat(useCase.plan("tap/pricing")).isEqualTo(new RepoPlan("pricing", false, "git.corp.example", true));

        // a base that was configured wins, and its host is trusted
        WorkspaceUseCase configured = newUseCase("https://code.corp.example");
        assertThat(configured.status().block().gitBase()).isEqualTo("https://code.corp.example");
        assertThat(configured.plan("tap/pricing")).isEqualTo(new RepoPlan("pricing", false, "code.corp.example", true));
    }

    @Test
    void neverShowsCredentialsKeptInAnOrigin() throws Exception {
        useCase.use(url("checkout"), null, false).block();
        git(workspace.resolve("checkout"), "remote", "set-url", "origin", "https://jdoe:ghp_secret123@github.com/acme/checkout.git");

        Repo repo = useCase.status().block().repos().get(0);

        assertThat(repo.origin()).isEqualTo("https://github.com/acme/checkout.git");
        assertThat(repo.toString()).doesNotContain("ghp_secret123").doesNotContain("jdoe");
    }

    @Test
    void readsTheOriginFromTheConfigFile() throws Exception {
        Path folder = Files.createDirectories(temp.resolve("handmade/.git")).getParent();
        Files.writeString(folder.resolve(".git/config"), """
                [core]
                \trepositoryformatversion = 0
                [remote "upstream"]
                \turl = https://github.com/other/thing.git
                [remote "origin"]
                \tfetch = +refs/heads/*:refs/remotes/origin/*
                \turl = git@github.com:acme/checkout.git
                [branch "main"]
                \tremote = origin
                """);

        assertThat(WorkspaceUseCase.originUrl(folder)).isEqualTo("git@github.com:acme/checkout.git");
        assertThat(WorkspaceUseCase.originUrl(temp.resolve("missing"))).isNull();
        assertThat(WorkspaceUseCase.baseOf("git@github.com:acme/checkout.git")).isEqualTo("git@github.com");
        assertThat(WorkspaceUseCase.baseOf("https://user@Git.Example.com/acme/checkout.git")).isEqualTo("https://git.example.com");
        assertThat(WorkspaceUseCase.baseOf("ssh://git@git.example.com:7999/proj/repo.git")).isEqualTo("ssh://git@git.example.com:7999");
        assertThat(WorkspaceUseCase.baseOf("/tmp/local/repo")).isNull();
        assertThat(WorkspaceUseCase.baseOf(null)).isNull();
    }

    @Test
    void theSameRepositoryOverAnotherProtocolIsReused() throws Exception {
        useCase.use(url("checkout"), null, false).block();
        git(workspace.resolve("checkout"), "remote", "set-url", "origin", "ssh://git@git.example.com:7999/tap/checkout.git");

        // the fetch fails (no such server), but the folder is recognised as the same repository
        RepoResult result = useCase.use("https://git.example.com/scm/tap/checkout.git", null, false).block();

        assertThat(result.cloned()).isFalse();
        assertThat(result.repo().name()).isEqualTo("checkout");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private List<String> leftovers() throws IOException {
        try (Stream<Path> children = Files.list(workspace)) {
            return children.map(child -> child.getFileName().toString()).filter(name -> name.startsWith(".")).toList();
        }
    }

    private static void commit(Path repo, String file, String content, String message) throws Exception {
        Files.writeString(repo.resolve(file), content);
        git(repo, "add", "-A");
        git(repo, "-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-q", "-m", message);
    }

    private static void git(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        ProcessRunner.Output output = ProcessRunner.run(command, directory, Map.of(), Duration.ofSeconds(30));
        assertThat(output.succeeded()).as("git %s: %s", String.join(" ", args), output.stderr()).isTrue();
    }
}
