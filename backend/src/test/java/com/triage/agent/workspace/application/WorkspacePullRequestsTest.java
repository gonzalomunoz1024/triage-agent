package com.triage.agent.workspace.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.adapters.outbound.ProcessGitCliAdapter;
import com.triage.agent.workspace.domain.PullRequestPlan;
import com.triage.agent.workspace.domain.PullRequestPlan.Commit;
import com.triage.agent.workspace.domain.PullRequestPlan.HostKind;
import com.triage.agent.workspace.domain.PullRequestStep;
import com.triage.agent.workspace.domain.RepoChanges;
import com.triage.agent.workspace.ports.outbound.GitCliPort;

import reactor.core.publisher.Mono;

/**
 * Uses the real git: a repository in a temporary workspace folder, cloned from another temporary
 * folder that stands in for the server. Nothing leaves the machine.
 */
class WorkspacePullRequestsTest {

    private static final String BRANCH = "triage/fix-pricing-url";
    private static final String MESSAGE = "Point checkout at port 8081\n\nPricing moved.\nSee the config.";

    @TempDir
    Path temp;

    private Path workspace;
    /** what origin points to: the server's side */
    private Path server;
    private Path repo;
    private WorkspaceUseCase useCase;
    private WorkspacePullRequests pulls;

    @BeforeEach
    void setUp() throws Exception {
        server = Files.createDirectories(temp.resolve("server/acme/checkout"));
        git(server, "init", "-q", "-b", "main");
        git(server, "config", "user.name", "Server Side");
        git(server, "config", "user.email", "server@example.com");
        Files.createDirectories(server.resolve("config"));
        Files.writeString(server.resolve("README.md"), "# checkout\n\nPricing is reached on port 8080.\n");
        Files.writeString(server.resolve("config/application.yml"), "pricing:\n  url: http://pricing-service:8080\n");
        Files.writeString(server.resolve("NOTES.md"), "notes\n");
        git(server, "add", "-A");
        git(server, "commit", "-q", "-m", "First commit");

        workspace = Files.createDirectories(temp.resolve("workspace"));
        git(workspace, "clone", "-q", "file://" + server, "checkout");
        repo = workspace.resolve("checkout");
        git(repo, "config", "user.name", "Dana Tester");
        git(repo, "config", "user.email", "dana@example.com");

        useCase = new WorkspaceUseCase(new ProcessGitCliAdapter(""), Clock.systemUTC(), workspace.toString(), "", "github.com", 900, 120);
        pulls = new WorkspacePullRequests(useCase, new ProcessGitCliAdapter(""));
    }

    // ── where it stands ──────────────────────────────────────────────────────

    @Test
    void saysWhereAnUntouchedRepositoryStands() {
        PullRequestPlan plan = pulls.plan("checkout").block();

        assertThat(plan.name()).isEqualTo("checkout");
        assertThat(plan.branch()).isEqualTo("main");
        // a pull request would ask to merge into the branch the work starts from
        assertThat(plan.base()).isEqualTo("main");
        assertThat(plan.ownBranch()).isFalse();
        assertThat(plan.changedFiles()).isZero();
        assertThat(plan.unpushed()).isZero();
        assertThat(plan.pushed()).isFalse();
        assertThat(plan.commits()).isEmpty();
        assertThat(plan.identity().name()).isEqualTo("Dana Tester");
        assertThat(plan.identity().email()).isEqualTo("dana@example.com");
        // a folder on this machine is no server
        assertThat(plan.remote().host()).isNull();
        assertThat(plan.remote().kind()).isEqualTo(HostKind.UNKNOWN);
        assertThat(plan.remote().web()).isNull();
        assertThat(plan.url()).isNull();
        assertThat(plan.title()).isNull();
        assertThat(plan.description()).isNull();
        assertThat(plan.problem()).isNull();
    }

    @Test
    void countsEveryChangedFileUntrackedOnesToo() throws Exception {
        fix();
        Files.createDirectories(repo.resolve("docs/how"));
        Files.writeString(repo.resolve("docs/how/one.md"), "one\n");
        Files.writeString(repo.resolve("docs/how/two.md"), "two\n");

        PullRequestPlan plan = pulls.plan("checkout").block();

        // README.md, config/application.yml and the two new files, each counted by itself
        assertThat(plan.changedFiles()).isEqualTo(4);
        assertThat(plan.ownBranch()).isFalse();
        assertThat(plan.unpushed()).isZero();
        assertThat(plan.problem()).isNull();
    }

    @Test
    void findsTheRepositoryWhateverTheCaseOfItsNameAndSaysTheNameAsAsked() {
        PullRequestPlan plan = pulls.plan(" Checkout ").block();

        assertThat(plan.name()).isEqualTo("Checkout");
        assertThat(plan.branch()).isEqualTo("main");
        assertThat(plan.problem()).isNull();
    }

    @Test
    void aNameThatIsNoRepositoryThereIsAnsweredInWords() throws Exception {
        Files.createDirectories(workspace.resolve("plain-folder"));

        for (String name : List.of("nope", "../..", "checkout/.git", "..", ".", "plain-folder", "/etc", "")) {
            PullRequestPlan plan = pulls.plan(name).block();

            assertThat(plan.problem()).as(name).isEqualTo("There is no repository " + name + " in the workspace folder.");
            assertThat(plan.branch()).isNull();
            assertThat(plan.commits()).isEmpty();
            assertThat(plan.identity().name()).isNull();
            assertThat(plan.remote().kind()).isEqualTo(HostKind.UNKNOWN);
        }
        assertThat(pulls.plan(null).block().problem()).isEqualTo("There is no repository  in the workspace folder.");
    }

    @Test
    void neverLeavesTheWorkspaceFolderForACommitOrAPush() throws Exception {
        // a repository right above the workspace: reachable by "..", and it must stay untouched
        git(temp, "init", "-q", "-b", "main");
        Files.writeString(temp.resolve("outside.txt"), "outside\n");

        for (String name : List.of("..", "../..", "checkout/..", "checkout/.git", "../workspace/checkout")) {
            PullRequestStep commit = pulls.commit(name, BRANCH, MESSAGE, List.of("outside.txt")).block();
            PullRequestStep push = pulls.push(name).block();

            assertThat(commit.done()).as(name).isFalse();
            assertThat(commit.problem()).isEqualTo("There is no repository " + name + " in the workspace folder.");
            assertThat(push.done()).isFalse();
            assertThat(push.problem()).isEqualTo(commit.problem());
        }
        assertThat(out(temp, "status", "--porcelain")).contains("?? outside.txt");
        assertThat(out(temp, "branch", "--list")).doesNotContain("triage");
    }

    @Test
    void saysWhenNoBranchIsCheckedOut() throws Exception {
        git(repo, "checkout", "-q", "--detach");
        fix();

        PullRequestPlan plan = pulls.plan("checkout").block();
        PullRequestStep step = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();

        assertThat(plan.branch()).isNull();
        assertThat(plan.base()).isNull();
        assertThat(plan.problem()).isEqualTo("No branch is checked out in checkout: git is on a commit by itself."
                + " Switch it to a branch first, and a pull request can start from there.");
        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo(plan.problem());
        assertThat(out(repo, "branch", "--list", BRANCH)).isBlank();
    }

    @Test
    void saysWhenThereIsNoOriginToPushTo() throws Exception {
        git(repo, "remote", "remove", "origin");
        fix();

        PullRequestPlan plan = pulls.plan("checkout").block();
        PullRequestStep step = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();

        assertThat(plan.problem()).isEqualTo("checkout has no origin, so there is nowhere to push a branch to.");
        assertThat(plan.branch()).isEqualTo("main");
        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo(plan.problem());
        assertThat(current()).isEqualTo("main");
    }

    @Test
    void saysWhenNothingWasEverCommitted() throws Exception {
        Path fresh = Files.createDirectories(workspace.resolve("fresh"));
        git(fresh, "init", "-q", "-b", "main");
        git(fresh, "remote", "add", "origin", "file://" + server);
        Files.writeString(fresh.resolve("a.txt"), "a\n");

        PullRequestPlan plan = pulls.plan("fresh").block();

        assertThat(plan.problem()).isEqualTo("fresh has no commit yet, so there is no branch a pull request could go into.");
        assertThat(pulls.commit("fresh", BRANCH, MESSAGE, List.of("a.txt")).block().done()).isFalse();
    }

    @Test
    void doesNotAnswerForARepositoryAboveTheFolder() throws Exception {
        // a folder that only looks like a repository: git would go up and find the workspace's parent
        git(temp, "init", "-q", "-b", "main");
        Path fake = Files.createDirectories(workspace.resolve("fake"));
        Files.createDirectories(fake.resolve(".git"));

        PullRequestPlan plan = pulls.plan("fake").block();

        assertThat(plan.problem()).isNotNull();
        assertThat(plan.branch()).isNull();
        assertThat(pulls.commit("fake", BRANCH, MESSAGE, List.of("x")).block().done()).isFalse();
        assertThat(pulls.push("fake").block().done()).isFalse();
    }

    @Test
    void saysWhenGitIsNotInstalled() {
        WorkspacePullRequests without = new WorkspacePullRequests(useCase, new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return Optional.empty();
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                return Mono.error(new AssertionError("git must not be run"));
            }
        });

        assertThat(without.plan("checkout").block().problem()).startsWith("git was not found on this Mac.");
        assertThat(without.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block().problem())
                .startsWith("git was not found on this Mac.");
        assertThat(without.push("checkout").block().done()).isFalse();
    }

    // ── commit ───────────────────────────────────────────────────────────────

    @Test
    void makesANewBranchCommitsTheChosenFilesAndNotesWhereItStarted() throws Exception {
        fix();
        Files.writeString(repo.resolve("NOTES.md"), "my own notes\n");
        String before = out(repo, "rev-parse", "main").strip();

        PullRequestStep step = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md", "config/application.yml")).block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        assertThat(step.output()).isNull();
        assertThat(current()).isEqualTo(BRANCH);
        assertThat(out(repo, "config", "--get", "branch." + BRANCH + ".triage-base").strip()).isEqualTo("main");
        // the commit holds the two files and is signed by the person, with the message as it was typed
        assertThat(out(repo, "show", "--name-status", "--format=%an <%ae>%n%s%n%b", "HEAD"))
                .isEqualTo("Dana Tester <dana@example.com>\nPoint checkout at port 8081\nPricing moved.\nSee the config.\n\n\n"
                        + "M\tREADME.md\nM\tconfig/application.yml\n");
        // what was not chosen is still there, uncommitted
        assertThat(out(repo, "status", "--porcelain")).isEqualTo(" M NOTES.md\n");
        // the branch the work started from did not move
        assertThat(out(repo, "rev-parse", "main").strip()).isEqualTo(before);
        assertThat(out(repo, "rev-parse", BRANCH + "~1").strip()).isEqualTo(before);

        PullRequestPlan plan = step.plan();
        assertThat(plan.branch()).isEqualTo(BRANCH);
        assertThat(plan.base()).isEqualTo("main");
        assertThat(plan.ownBranch()).isTrue();
        assertThat(plan.changedFiles()).isEqualTo(1);
        assertThat(plan.unpushed()).isEqualTo(1);
        assertThat(plan.pushed()).isFalse();
        assertThat(plan.commits()).extracting(Commit::subject).containsExactly("Point checkout at port 8081");
        assertThat(plan.commits().get(0).id()).isEqualTo(out(repo, "rev-parse", "--short", "HEAD").strip());
        assertThat(plan.title()).isEqualTo("Point checkout at port 8081");
        assertThat(plan.description()).isEqualTo("Pricing moved.\nSee the config.");
        assertThat(plan.url()).isNull();
        assertThat(plan.problem()).isNull();
        // and the plan read by itself says the same
        assertThat(pulls.plan("checkout").block()).isEqualTo(plan);
        // nothing went to the server
        assertThat(out(server, "branch", "--list", BRANCH)).isBlank();
    }

    @Test
    void commitsANewFileADeletedOneAndOneThatWasMoved() throws Exception {
        Files.createDirectories(repo.resolve("docs"));
        Files.writeString(repo.resolve("docs/pricing.md"), "new\n");
        Files.delete(repo.resolve("NOTES.md"));
        git(repo, "mv", "config/application.yml", "config/app.yml");
        Files.writeString(repo.resolve("config/app.yml"), "pricing:\n  url: http://pricing-service:8081\n");

        PullRequestStep step = pulls.commit("checkout", BRANCH, "Tidy up",
                List.of("docs/pricing.md", "NOTES.md", "config/app.yml")).block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        // the old name of the moved file went with the new one
        assertThat(out(repo, "show", "--name-status", "--no-renames", "--format=", "HEAD"))
                .isEqualTo("D\tNOTES.md\nA\tconfig/app.yml\nD\tconfig/application.yml\nA\tdocs/pricing.md\n");
        assertThat(out(repo, "status", "--porcelain")).isEmpty();
        assertThat(step.plan().changedFiles()).isZero();
    }

    @Test
    void leavesOutOfTheCommitWhatElseIsStaged() throws Exception {
        fix();
        Files.writeString(repo.resolve("NOTES.md"), "staged by somebody\n");
        git(repo, "add", "NOTES.md", "config/application.yml");

        PullRequestStep step = pulls.commit("checkout", BRANCH, "Only the README", List.of("README.md")).block();

        assertThat(step.done()).isTrue();
        assertThat(out(repo, "show", "--name-status", "--format=", "HEAD")).isEqualTo("M\tREADME.md\n");
        // still staged, still not committed
        assertThat(out(repo, "status", "--porcelain")).isEqualTo("M  NOTES.md\nM  config/application.yml\n");
    }

    @Test
    void takesAPathForWhatItIsAndNotForAPattern() throws Exception {
        Files.writeString(repo.resolve("a*.txt"), "the star is in my name\n");
        Files.writeString(repo.resolve("ab.txt"), "matched by the pattern, not chosen\n");
        Files.writeString(repo.resolve(":(top)odd.txt"), "odd\n");

        PullRequestStep step = pulls.commit("checkout", BRANCH, "Odd names", List.of("a*.txt", ":(top)odd.txt")).block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        assertThat(out(repo, "show", "--name-status", "--format=", "HEAD")).isEqualTo("A\t:(top)odd.txt\nA\ta*.txt\n");
        assertThat(out(repo, "status", "--porcelain")).isEqualTo("?? ab.txt\n");
    }

    @Test
    void theNextCommitGoesOntoTheBranchThatWasMade() throws Exception {
        fix();
        assertThat(pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block().done()).isTrue();

        // another name is refused: the repository is on its own branch now
        PullRequestStep other = pulls.commit("checkout", "triage/another", "More", List.of("config/application.yml")).block();
        assertThat(other.done()).isFalse();
        assertThat(other.problem()).isEqualTo("checkout is on " + BRANCH + ", a branch made here for a pull request into main."
                + " The commit goes onto " + BRANCH + ".");
        assertThat(out(repo, "branch", "--list", "triage/another")).isBlank();

        PullRequestStep second = pulls.commit("checkout", BRANCH, "And the config", List.of("config/application.yml")).block();

        assertThat(second.problem()).isNull();
        assertThat(second.done()).isTrue();
        assertThat(current()).isEqualTo(BRANCH);
        assertThat(second.plan().unpushed()).isEqualTo(2);
        assertThat(second.plan().commits()).extracting(Commit::subject)
                .containsExactly("And the config", "Point checkout at port 8081");
        // the request is named after the first commit of the branch
        assertThat(second.plan().title()).isEqualTo("Point checkout at port 8081");
        assertThat(second.plan().base()).isEqualTo("main");
    }

    @Test
    void refusesABranchNameThatCannotBeOne() throws Exception {
        fix();
        String status = out(repo, "status", "--porcelain");

        for (String name : List.of("a..b", "-x", "has space", "x.lock", "@{-1}", "HEAD", "ends/", "a//b", ".hidden", "a/.b",
                "tab\there", "x~1", "x^", "x:y", "what?", "st*r", "back\\slash", "a.", "x".repeat(101))) {
            PullRequestStep step = pulls.commit("checkout", name, MESSAGE, List.of("README.md")).block();

            assertThat(step.done()).as(name).isFalse();
            assertThat(step.problem()).as(name).isNotBlank();
            assertThat(step.plan().branch()).isEqualTo("main");
        }
        assertThat(pulls.commit("checkout", " ", MESSAGE, List.of("README.md")).block().problem())
                .isEqualTo("Give the new branch a name first.");
        assertThat(pulls.commit("checkout", null, MESSAGE, List.of("README.md")).block().problem())
                .isEqualTo("Give the new branch a name first.");
        assertThat(pulls.commit("checkout", "a..b", MESSAGE, List.of("README.md")).block().problem())
                .isEqualTo("\"a..b\" cannot be the name of a branch. Use letters, digits, dashes and slashes, for example"
                        + " triage/fix-pricing-url.");
        assertThat(pulls.commit("checkout", "x".repeat(101), MESSAGE, List.of("README.md")).block().problem())
                .isEqualTo("A branch name can be at most 100 characters long.");
        // nothing happened
        assertThat(current()).isEqualTo("main");
        assertThat(out(repo, "branch", "--list").strip()).isEqualTo("* main");
        assertThat(out(repo, "status", "--porcelain")).isEqualTo(status);
        // git answers 1 when no setting matches: nothing was noted
        assertThat(run(repo, "config", "--get-regexp", "triage").stdout()).isEmpty();
    }

    @Test
    void refusesTheBranchTheWorkStartedFromAndANameThatIsTaken() throws Exception {
        git(repo, "branch", "triage/taken-here");
        git(server, "branch", "release/1.4");
        git(repo, "fetch", "-q", "origin");
        fix();

        PullRequestStep onStarted = pulls.commit("checkout", "main", MESSAGE, List.of("README.md")).block();
        PullRequestStep takenHere = pulls.commit("checkout", "triage/taken-here", MESSAGE, List.of("README.md")).block();
        PullRequestStep takenThere = pulls.commit("checkout", "release/1.4", MESSAGE, List.of("README.md")).block();

        assertThat(onStarted.done()).isFalse();
        assertThat(onStarted.problem()).isEqualTo("main is the branch the work started from. A pull request needs a branch"
                + " of its own, so give the new branch another name.");
        assertThat(takenHere.done()).isFalse();
        assertThat(takenHere.problem()).isEqualTo("There is a branch triage/taken-here here already. Give the new branch another name.");
        assertThat(takenThere.done()).isFalse();
        assertThat(takenThere.problem()).isEqualTo("There is a branch release/1.4 on the server already. Give the new branch another name.");
        assertThat(current()).isEqualTo("main");
        assertThat(out(repo, "log", "--oneline", "main")).hasLineCount(1);
        assertThat(out(repo, "status", "--porcelain")).isEqualTo(" M README.md\n M config/application.yml\n");
        // a name that only starts like a taken one is free
        assertThat(pulls.commit("checkout", "triage/taken", MESSAGE, List.of("README.md")).block().done()).isTrue();
    }

    @Test
    void refusesAPathThatIsNotAChangedFileOfTheRepository() throws Exception {
        fix();
        Files.writeString(temp.resolve("outside.txt"), "outside\n");

        Map<String, String> refused = Map.ofEntries(
                Map.entry("../outside.txt", "../outside.txt is not a path inside the repository."),
                Map.entry("../../outside.txt", "../../outside.txt is not a path inside the repository."),
                Map.entry("config/../../outside.txt", "config/../../outside.txt is not a path inside the repository."),
                Map.entry("/etc/hosts", "/etc/hosts is not a path inside the repository."),
                Map.entry("./README.md", "./README.md is not a path inside the repository."),
                Map.entry("config//application.yml", "config//application.yml is not a path inside the repository."),
                Map.entry("config\\application.yml", "config\\application.yml is not a path inside the repository."),
                Map.entry(".git/config", ".git/config is inside git's own folder, which is never committed."),
                Map.entry("sub/.GIT/hooks/pre-commit", "sub/.GIT/hooks/pre-commit is inside git's own folder, which is never committed."),
                Map.entry("NOTES.md", "NOTES.md is not changed, so there is nothing of it to commit. Refresh the list of changes."),
                Map.entry("no/such/file.txt", "no/such/file.txt is not changed, so there is nothing of it to commit. Refresh the list of changes."),
                Map.entry("config", "config is not changed, so there is nothing of it to commit. Refresh the list of changes."),
                Map.entry("*", "* is not changed, so there is nothing of it to commit. Refresh the list of changes."),
                Map.entry(".", ". is not a path inside the repository."),
                Map.entry(" ", "One of the files to commit has no path."));
        for (Map.Entry<String, String> entry : refused.entrySet()) {
            // a good path beside the bad one does not get it through
            PullRequestStep step = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md", entry.getKey())).block();

            assertThat(step.done()).as(entry.getKey()).isFalse();
            assertThat(step.problem()).as(entry.getKey()).isEqualTo(entry.getValue());
        }
        List<String> withNull = new ArrayList<>(List.of("README.md"));
        withNull.add(null);
        assertThat(pulls.commit("checkout", BRANCH, MESSAGE, withNull).block().problem())
                .isEqualTo("One of the files to commit has no path.");
        assertThat(current()).isEqualTo("main");
        assertThat(out(repo, "branch", "--list").strip()).isEqualTo("* main");
        assertThat(out(repo, "status", "--porcelain")).isEqualTo(" M README.md\n M config/application.yml\n");
    }

    @Test
    void refusesAFolderWithARepositoryOfItsOwn() throws Exception {
        Path nested = Files.createDirectories(repo.resolve("vendor/lib"));
        git(nested, "init", "-q", "-b", "main");
        Files.writeString(nested.resolve("x.txt"), "x\n");
        git(nested, "add", "-A");
        git(nested, "-c", "user.name=T", "-c", "user.email=t@example.com", "commit", "-q", "-m", "inner");

        PullRequestStep step = pulls.commit("checkout", BRANCH, MESSAGE, List.of("vendor/lib/")).block();

        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo("vendor/lib/ is a folder with a repository of its own. It cannot go into a commit from here.");
        assertThat(current()).isEqualTo("main");
    }

    @Test
    void refusesACommitWithoutAMessageOrWithoutFiles() throws Exception {
        fix();

        assertThat(pulls.commit("checkout", BRANCH, "  \n ", List.of("README.md")).block().problem())
                .isEqualTo("Write a message for the commit first.");
        assertThat(pulls.commit("checkout", BRANCH, null, List.of("README.md")).block().problem())
                .isEqualTo("Write a message for the commit first.");
        assertThat(pulls.commit("checkout", BRANCH, "x".repeat(20_001), List.of("README.md")).block().problem())
                .isEqualTo("The commit message is longer than 20,000 characters. Shorten it.");
        assertThat(pulls.commit("checkout", BRANCH, "bell\u0007", List.of("README.md")).block().problem())
                .isEqualTo("The commit message has characters in it that git cannot take. Type it again as plain text.");
        assertThat(pulls.commit("checkout", BRANCH, MESSAGE, List.of()).block().problem())
                .isEqualTo("Choose at least one file to commit.");
        assertThat(pulls.commit("checkout", BRANCH, MESSAGE, null).block().problem())
                .isEqualTo("Choose at least one file to commit.");
        assertThat(current()).isEqualTo("main");
        assertThat(out(repo, "branch", "--list").strip()).isEqualTo("* main");

        git(repo, "checkout", "-q", "--", ".");
        assertThat(pulls.commit("checkout", BRANCH, MESSAGE, List.of()).block().problem())
                .isEqualTo("Nothing is changed in checkout that could be committed.");
    }

    @Test
    void aMessageKeepsItsLinesAndWindowsLineEndsAreTakenOut() throws Exception {
        fix();

        PullRequestStep step = pulls.commit("checkout", BRANCH, "  -m is no option here\r\n\r\n# not a comment\r\n\ttabbed  ",
                List.of("README.md")).block();

        assertThat(step.done()).isTrue();
        assertThat(out(repo, "log", "-1", "--format=%B")).isEqualTo("-m is no option here\n\n# not a comment\n\ttabbed\n\n");
        assertThat(step.plan().title()).isEqualTo("-m is no option here");
        assertThat(step.plan().description()).isEqualTo("# not a comment\n\ttabbed");
    }

    @Test
    void refusesBeforeAnythingChangesWhenGitDoesNotKnowWhoThePersonIs() throws Exception {
        fix();
        WorkspacePullRequests nameless = new WorkspacePullRequests(useCase, withSettings("user.name=", "user.email="));

        PullRequestPlan plan = nameless.plan("checkout").block();
        PullRequestStep step = nameless.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();

        assertThat(plan.identity().name()).isNull();
        assertThat(plan.identity().email()).isNull();
        assertThat(plan.problem()).isNull();
        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo("git does not know yet who you are, so it cannot sign a commit. In Terminal, run:"
                + " git config --global user.name \"Your Name\" and then: git config --global user.email \"you@example.com\""
                + " (your own name and work email), then commit again.");
        assertThat(current()).isEqualTo("main");
        assertThat(out(repo, "branch", "--list").strip()).isEqualTo("* main");
        // a name without an email is not enough either
        WorkspacePullRequests half = new WorkspacePullRequests(useCase, withSettings("user.email="));
        assertThat(half.plan("checkout").block().identity().name()).isEqualTo("Dana Tester");
        assertThat(half.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block().done()).isFalse();
    }

    @Test
    void aCheckThatRefusesTheCommitLeavesTheChangesOnTheNewBranchAndASecondTryWorks() throws Exception {
        fix();
        Path hook = repo.resolve(".git/hooks/pre-commit");
        Files.createDirectories(hook.getParent());
        Files.writeString(hook, "#!/bin/sh\necho 'lint: README.md has a line that is too long' >&2\n"
                + "echo 'see https://dana:s3cret@lint.example.com/rules'\nexit 1\n");
        Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"));

        PullRequestStep refused = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md", "config/application.yml")).block();

        assertThat(refused.done()).isFalse();
        assertThat(refused.problem()).isEqualTo("git did not make the commit. A check of the repository's own may have refused it."
                + " What git said is below. Your changes are still there, now on the new branch " + BRANCH + ".");
        // what the check wrote, line by line, and no password
        assertThat(refused.output()).isEqualTo("lint: README.md has a line that is too long\nsee https://lint.example.com/rules");
        assertThat(current()).isEqualTo(BRANCH);
        assertThat(out(repo, "log", "--oneline")).hasLineCount(1);
        assertThat(out(repo, "status", "--porcelain")).isEqualTo("M  README.md\nM  config/application.yml\n");
        assertThat(refused.plan().branch()).isEqualTo(BRANCH);
        assertThat(refused.plan().ownBranch()).isTrue();
        assertThat(refused.plan().base()).isEqualTo("main");
        assertThat(refused.plan().changedFiles()).isEqualTo(2);
        assertThat(refused.plan().unpushed()).isZero();

        Files.delete(hook);
        PullRequestStep again = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md", "config/application.yml")).block();

        assertThat(again.problem()).isNull();
        assertThat(again.done()).isTrue();
        assertThat(again.plan().unpushed()).isEqualTo(1);
        assertThat(out(repo, "status", "--porcelain")).isEmpty();
    }

    @Test
    void refusesWhileAMergeIsUnsettled() throws Exception {
        git(repo, "checkout", "-q", "-b", "side");
        Files.writeString(repo.resolve("README.md"), "# checkout, their way\n");
        git(repo, "commit", "-q", "-am", "theirs");
        git(repo, "checkout", "-q", "main");
        Files.writeString(repo.resolve("README.md"), "# checkout, my way\n");
        git(repo, "commit", "-q", "-am", "mine");
        assertThat(run(repo, "merge", "side").succeeded()).isFalse();

        PullRequestStep step = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();

        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo("checkout has a file a merge left unsettled (README.md). Settle that first, then commit.");
        assertThat(current()).isEqualTo("main");
    }

    // ── commits an agent already made ────────────────────────────────────────

    @Test
    void movesCommitsAnAgentMadeOnTheStartedBranchToANewBranch() throws Exception {
        fix();
        git(repo, "commit", "-q", "-am", "Agent: point checkout at port 8081");
        Files.writeString(repo.resolve("NOTES.md"), "not committed yet\n");
        String agentCommit = out(repo, "rev-parse", "HEAD").strip();
        String onServer = out(repo, "rev-parse", "origin/main").strip();

        PullRequestPlan before = pulls.plan("checkout").block();
        assertThat(before.ownBranch()).isFalse();
        assertThat(before.unpushed()).isEqualTo(1);
        assertThat(before.commits()).extracting(Commit::subject).containsExactly("Agent: point checkout at port 8081");
        assertThat(before.title()).isNull();

        PullRequestStep step = pulls.commit("checkout", BRANCH, null, List.of()).block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        assertThat(step.output()).isNull();
        assertThat(current()).isEqualTo(BRANCH);
        // no commit was made: the branch is where the agent's commit is
        assertThat(out(repo, "rev-parse", "HEAD").strip()).isEqualTo(agentCommit);
        // the started branch is back where the server has it, and still follows it
        assertThat(out(repo, "rev-parse", "main").strip()).isEqualTo(onServer);
        assertThat(out(repo, "config", "--get", "branch.main.merge").strip()).isEqualTo("refs/heads/main");
        assertThat(out(repo, "config", "--get", "branch.main.remote").strip()).isEqualTo("origin");
        assertThat(out(repo, "config", "--get", "branch." + BRANCH + ".triage-base").strip()).isEqualTo("main");
        // what was not committed came along untouched
        assertThat(out(repo, "status", "--porcelain")).isEqualTo(" M NOTES.md\n");
        assertThat(step.plan().ownBranch()).isTrue();
        assertThat(step.plan().base()).isEqualTo("main");
        assertThat(step.plan().unpushed()).isEqualTo(1);
        assertThat(step.plan().title()).isEqualTo("Agent: point checkout at port 8081");
        assertThat(step.plan().changedFiles()).isEqualTo(1);
    }

    @Test
    void aCommitFromTheStartedBranchTakesAnAgentsCommitsAlong() throws Exception {
        fix();
        git(repo, "commit", "-q", "-m", "Agent: the README", "--", "README.md");
        String onServer = out(repo, "rev-parse", "origin/main").strip();

        PullRequestStep step = pulls.commit("checkout", BRANCH, "And the config", List.of("config/application.yml")).block();

        assertThat(step.done()).isTrue();
        assertThat(step.plan().unpushed()).isEqualTo(2);
        assertThat(step.plan().commits()).extracting(Commit::subject).containsExactly("And the config", "Agent: the README");
        assertThat(step.plan().title()).isEqualTo("Agent: the README");
        assertThat(out(repo, "rev-parse", "main").strip()).isEqualTo(onServer);
    }

    @Test
    void movesNothingWhenThereIsNoCommitToMove() throws Exception {
        PullRequestStep clean = pulls.commit("checkout", BRANCH, null, List.of()).block();

        assertThat(clean.done()).isFalse();
        assertThat(clean.problem()).isEqualTo("Nothing is changed in checkout that could be committed.");
        assertThat(current()).isEqualTo("main");
        assertThat(out(repo, "branch", "--list").strip()).isEqualTo("* main");
    }

    // ── push ─────────────────────────────────────────────────────────────────

    @Test
    void pushesTheBranchItMadeAndTheBranchFollowsTheServerFromThenOn() throws Exception {
        fix();
        pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md", "config/application.yml")).block();
        String commit = out(repo, "rev-parse", "HEAD").strip();

        PullRequestStep step = pulls.push("checkout").block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        assertThat(step.output()).isNull();
        assertThat(out(server, "rev-parse", "refs/heads/" + BRANCH).strip()).isEqualTo(commit);
        assertThat(out(repo, "rev-parse", "--abbrev-ref", BRANCH + "@{upstream}").strip()).isEqualTo("origin/" + BRANCH);
        // main on the server is where it was
        assertThat(out(server, "log", "--oneline", "main")).hasLineCount(1);
        PullRequestPlan plan = step.plan();
        assertThat(plan.pushed()).isTrue();
        assertThat(plan.unpushed()).isZero();
        assertThat(plan.commits()).isEmpty();
        assertThat(plan.ownBranch()).isTrue();
        assertThat(plan.title()).isEqualTo("Point checkout at port 8081");
        // a folder on this machine has no page to open
        assertThat(plan.url()).isNull();
        assertThat(plan.remote().kind()).isEqualTo(HostKind.UNKNOWN);
        assertThat(pulls.plan("checkout").block()).isEqualTo(plan);

        // a later commit is pushed the same way
        Files.writeString(repo.resolve("NOTES.md"), "more\n");
        PullRequestStep more = pulls.commit("checkout", BRANCH, "More", List.of("NOTES.md")).block();
        assertThat(more.plan().pushed()).isTrue();
        assertThat(more.plan().unpushed()).isEqualTo(1);
        assertThat(more.plan().commits()).extracting(Commit::subject).containsExactly("More");
        assertThat(pulls.push("checkout").block().done()).isTrue();
        assertThat(out(server, "log", "--format=%s", BRANCH)).isEqualTo("More\nPoint checkout at port 8081\nFirst commit\n");
    }

    @Test
    void neverPushesABranchItDidNotMake() throws Exception {
        fix();
        git(repo, "commit", "-q", "-am", "Committed on main by hand");

        PullRequestStep step = pulls.push("checkout").block();

        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo("checkout is on main, which was not made here for a pull request, so it is not"
                + " pushed from here. Commit the changes to a new branch first.");
        assertThat(out(server, "log", "--oneline", "main")).hasLineCount(1);

        // nor a branch somebody made by hand
        git(repo, "checkout", "-q", "-b", "by-hand");
        assertThat(pulls.push("checkout").block().done()).isFalse();
        assertThat(out(server, "branch", "--list", "by-hand")).isBlank();
    }

    @Test
    void doesNotPushABranchThatHoldsNothingNew() throws Exception {
        git(repo, "config", "branch." + BRANCH + ".triage-base", "main");
        git(repo, "switch", "-q", "-c", BRANCH);

        PullRequestStep step = pulls.push("checkout").block();

        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo("There is no commit on " + BRANCH + " yet that main does not have. Commit first, then push.");
        assertThat(out(server, "branch", "--list", BRANCH)).isBlank();
    }

    @Test
    void asksGitForNothingForcedAmendedOrUnchecked() throws Exception {
        List<List<String>> asked = new ArrayList<>();
        GitCliPort real = new ProcessGitCliAdapter("");
        WorkspacePullRequests watched = new WorkspacePullRequests(useCase, new GitCliPort() {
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
        fix();
        git(repo, "commit", "-q", "-m", "Agent: the README", "--", "README.md");

        assertThat(watched.commit("checkout", BRANCH, MESSAGE, List.of("config/application.yml")).block().done()).isTrue();
        assertThat(watched.push("checkout").block().done()).isTrue();
        watched.plan("checkout").block();

        assertThat(asked).allSatisfy(args -> assertThat(args).doesNotContain("--force", "--force-with-lease", "--no-verify",
                "--amend", "--allow-empty", "reset", "rebase", "stash", "clean", "--mirror", "--all", "--tags", "--delete", "-D", "-d"));
        assertThat(asked).noneMatch(args -> args.stream().anyMatch(arg -> arg.startsWith("+")));
        // one push, of the one branch, by its full name
        assertThat(asked).filteredOn(args -> args.contains("push"))
                .containsExactly(List.of("push", "-u", "origin", "refs/heads/" + BRANCH + ":refs/heads/" + BRANCH));
        // the only -f is the one that sets the started branch back to its upstream, and nothing is lost by it
        assertThat(asked).filteredOn(args -> args.contains("-f"))
                .containsExactly(List.of("branch", "--no-track", "-f", "main", "main@{upstream}"));
        assertThat(out(repo, "branch", "--contains", out(repo, "rev-parse", BRANCH + "~1").strip())).contains(BRANCH);
        // the commit names its files and nothing else
        assertThat(asked).filteredOn(args -> args.contains("commit"))
                .containsExactly(List.of("--literal-pathspecs", "commit", "-q", "-m", MESSAGE, "--only", "--", "config/application.yml"));
    }

    @Test
    void givesTheAddressOfAFirmsOwnGitHubAfterThePush() throws Exception {
        asIfOn("https://github.example.com/acme/checkout.git");
        serverSays("remote: ", "Create a pull request for '" + BRANCH + "' on GitHub by visiting:",
                "     https://github.example.com/acme/checkout/pull/new/" + BRANCH, "");
        fix();
        PullRequestStep committed = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md", "config/application.yml")).block();
        assertThat(committed.plan().remote().host()).isEqualTo("github.example.com");
        assertThat(committed.plan().remote().web()).isEqualTo("https://github.example.com/acme/checkout");
        assertThat(committed.plan().url()).isNull();

        PullRequestStep step = pulls.push("checkout").block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        PullRequestPlan plan = step.plan();
        assertThat(plan.remote().kind()).isEqualTo(HostKind.GITHUB);
        assertThat(plan.url()).isEqualTo("https://github.example.com/acme/checkout/compare/main..." + BRANCH
                + "?expand=1&title=Point%20checkout%20at%20port%208081&body=Pricing%20moved.%0ASee%20the%20config.");
        // noted in the repository, so the address is the same when asked again later
        assertThat(out(repo, "config", "--get", "remote.origin.triage-host-kind").strip()).isEqualTo("github");
        assertThat(pulls.plan("checkout").block()).isEqualTo(plan);
    }

    @Test
    void believesTheServerOverItsNameAboutWhatKindItIs() throws Exception {
        // nothing in the name says GitLab, the server does
        asIfOn("git@code.example.com:shop/backend/checkout.git");
        serverSays("", "To create a merge request for " + BRANCH + ", visit:",
                "  https://code.example.com/shop/backend/checkout/-/merge_requests/new?merge_request%5Bsource_branch%5D=triage%2Ffix-pricing-url", "");
        fix();
        pulls.commit("checkout", BRANCH, "Fix the port", List.of("README.md")).block();
        // before the push it is taken for GitHub, as any unknown name is
        assertThat(pulls.plan("checkout").block().remote().kind()).isEqualTo(HostKind.GITHUB);

        PullRequestPlan plan = pulls.push("checkout").block().plan();

        assertThat(plan.remote().kind()).isEqualTo(HostKind.GITLAB);
        assertThat(plan.remote().host()).isEqualTo("code.example.com");
        assertThat(plan.remote().web()).isEqualTo("https://code.example.com/shop/backend/checkout");
        assertThat(plan.url()).isEqualTo("https://code.example.com/shop/backend/checkout/-/merge_requests/new"
                + "?merge_request%5Bsource_branch%5D=triage%2Ffix-pricing-url&merge_request%5Btarget_branch%5D=main"
                + "&merge_request%5Btitle%5D=Fix%20the%20port");
        assertThat(plan.description()).isNull();
    }

    @Test
    void goesByTheServersNameWhenItSaysNothing() throws Exception {
        asIfOn("ssh://git@bitbucket.example.org:7999/acme/checkout.git");
        fix();
        pulls.commit("checkout", BRANCH, "Fix the port", List.of("README.md")).block();

        PullRequestPlan plan = pulls.push("checkout").block().plan();

        assertThat(plan.remote().kind()).isEqualTo(HostKind.BITBUCKET);
        assertThat(plan.remote().host()).isEqualTo("bitbucket.example.org");
        assertThat(plan.url()).isEqualTo("https://bitbucket.example.org/acme/checkout/pull-requests/new?source=triage%2Ffix-pricing-url&dest=main");
        // nothing was said, so nothing is noted
        assertThat(run(repo, "config", "--get", "remote.origin.triage-host-kind").succeeded()).isFalse();
    }

    @Test
    void theRequestGoesIntoTheBranchTheWorkStartedFrom() throws Exception {
        git(server, "branch", "feature/dev");
        git(repo, "fetch", "-q", "origin");
        git(repo, "checkout", "-q", "feature/dev");
        asIfOn("https://github.com/acme/checkout.git");
        fix();

        pulls.commit("checkout", BRANCH, "Fix the port", List.of("README.md")).block();
        PullRequestPlan plan = pulls.push("checkout").block().plan();

        assertThat(plan.base()).isEqualTo("feature/dev");
        assertThat(plan.url()).isEqualTo("https://github.com/acme/checkout/compare/feature/dev..." + BRANCH
                + "?expand=1&title=Fix%20the%20port");
    }

    @Test
    void neverShowsAPasswordThatIsInTheOrigin() throws Exception {
        asIfOn("https://dana:s3cret@github.example.com/acme/checkout.git");
        fix();
        pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();

        PullRequestStep step = pulls.push("checkout").block();

        assertThat(step.done()).isTrue();
        assertThat(step.toString()).doesNotContain("s3cret").doesNotContain("dana:").doesNotContain("@github.example.com");
        assertThat(step.plan().remote().web()).isEqualTo("https://github.example.com/acme/checkout");
        assertThat(step.plan().url()).startsWith("https://github.example.com/acme/checkout/compare/main...");
        assertThat(pulls.plan("checkout").block().toString()).doesNotContain("s3cret");
        // nor when the push fails and git itself prints the address with the login in it
        PullRequestStep failed = pushAnswering(new ProcessRunner.Output(128, "",
                "fatal: Authentication failed for 'https://dana:s3cret@github.example.com/acme/checkout.git/'\n", false, false));
        assertThat(failed.done()).isFalse();
        assertThat(failed.problem()).isEqualTo("git has no working login for github.example.com. In Terminal, run: git ls-remote"
                + " https://github.example.com/acme/checkout.git and sign in once, then push again.");
        assertThat(failed.output()).isEqualTo("fatal: Authentication failed for 'https://github.example.com/acme/checkout.git/'");
        assertThat(failed.toString()).doesNotContain("s3cret").doesNotContain("dana:");
        // and what git prints is cleaned before it is shown
        assertThat(WorkspacePullRequests.said(new ProcessRunner.Output(128, "",
                "fatal: unable to access 'https://dana:s3cret@github.example.com/acme/checkout.git/': Could not resolve host\n",
                false, false))).isEqualTo("fatal: unable to access 'https://github.example.com/acme/checkout.git/': Could not resolve host");
    }

    @Test
    void saysWhenTheServerRefusesThePushAndShowsWhatItSaid() throws Exception {
        asIfOn("https://github.example.com/acme/checkout.git");
        Path hook = server.resolve(".git/hooks/pre-receive");
        Files.createDirectories(hook.getParent());
        Files.writeString(hook, "#!/bin/sh\necho 'Branch names must start with a ticket, like SHOP-123/...'\nexit 1\n");
        Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"));
        fix();
        pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();

        PullRequestStep step = pulls.push("checkout").block();

        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo("github.example.com refused the push: a rule or a check on the server said no."
                + " What git said is below.");
        assertThat(step.output()).contains("Branch names must start with a ticket, like SHOP-123/...").contains("hook declined");
        assertThat(step.plan().pushed()).isFalse();
        assertThat(step.plan().unpushed()).isEqualTo(1);
        assertThat(step.plan().url()).isNull();
        assertThat(out(server, "branch", "--list", BRANCH)).isBlank();
        // the commit is still here, on its branch
        assertThat(current()).isEqualTo(BRANCH);
    }

    @Test
    void doesNotOverwriteWhatSomebodyElsePushedToTheBranch() throws Exception {
        fix();
        pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();
        assertThat(pulls.push("checkout").block().done()).isTrue();
        // a colleague adds a commit to the branch on the server
        Path colleague = temp.resolve("colleague");
        git(temp, "clone", "-q", "--branch", BRANCH, "file://" + server, "colleague");
        Files.writeString(colleague.resolve("NOTES.md"), "from a colleague\n");
        git(colleague, "-c", "user.name=Col", "-c", "user.email=col@example.com", "commit", "-q", "-am", "A colleague's commit");
        git(colleague, "push", "-q", "origin", BRANCH);
        String theirs = out(server, "rev-parse", "refs/heads/" + BRANCH).strip();

        pulls.commit("checkout", BRANCH, "Mine on top", List.of("config/application.yml")).block();
        PullRequestStep step = pulls.push("checkout").block();

        assertThat(step.done()).isFalse();
        assertThat(step.problem()).isEqualTo("The branch " + BRANCH + " on origin has commits this Mac does not have, so git refused."
                + " Nothing was overwritten. In Terminal, in the repository's folder, run: git pull --rebase origin " + BRANCH
                + " and then push again.");
        assertThat(step.output()).contains("rejected");
        assertThat(out(server, "rev-parse", "refs/heads/" + BRANCH).strip()).isEqualTo(theirs);
    }

    @Test
    void putsAPushThatFailedIntoWordsThePersonCanActOn() throws Exception {
        asIfOn("https://github.example.com/acme/checkout.git");
        fix();
        pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();

        assertThat(pushAnswering(new ProcessRunner.Output(128, "",
                "fatal: Authentication failed for 'https://github.example.com/acme/checkout.git/'\n", false, false)).problem())
                .isEqualTo("git has no working login for github.example.com. In Terminal, run: git ls-remote"
                        + " https://github.example.com/acme/checkout.git and sign in once, then push again.");
        assertThat(pushAnswering(new ProcessRunner.Output(128, "",
                "remote: Permission to acme/checkout.git denied to dana.\nfatal: unable to access"
                        + " 'https://github.example.com/acme/checkout.git/': The requested URL returned error: 403\n", false, false)).problem())
                .isEqualTo("Your login on github.example.com may not push to this repository. Ask for write access to it, then push again.");
        assertThat(pushAnswering(new ProcessRunner.Output(128, "",
                "fatal: unable to access 'https://github.example.com/acme/checkout.git/': Could not resolve host: github.example.com\n",
                false, false)).problem())
                .isEqualTo("Could not reach github.example.com. Check the network or VPN, then push again.");
        assertThat(pushAnswering(new ProcessRunner.Output(1, "",
                "remote: error: GH006: Protected branch update failed for refs/heads/" + BRANCH + ".\n ! [remote rejected] x -> x (protected branch hook declined)\n",
                false, false)).problem())
                .isEqualTo("github.example.com refused the push: a rule or a check on the server said no. What git said is below.");
        PullRequestStep slow = pushAnswering(new ProcessRunner.Output(-1, "", "", true, false));
        assertThat(slow.problem()).isEqualTo("Pushing " + BRANCH + " took longer than 5 minutes and was stopped."
                + " Check the network or VPN, then push again.");
        assertThat(slow.output()).isNull();
        PullRequestStep odd = pushAnswering(new ProcessRunner.Output(1, "", "error: something nobody has seen before\n", false, false));
        assertThat(odd.done()).isFalse();
        assertThat(odd.problem()).isEqualTo("git could not push " + BRANCH + ". What git said is below.");
        // and when git printed nothing, the sentence does not point at anything
        PullRequestStep silent = pushAnswering(new ProcessRunner.Output(1, "", "", false, false));
        assertThat(silent.problem()).isEqualTo("git could not push " + BRANCH + ".");
        assertThat(silent.output()).isNull();
        assertThat(odd.output()).isEqualTo("error: something nobody has seen before");
        assertThat(odd.plan().pushed()).isFalse();
    }

    // ── what the page sends ──────────────────────────────────────────────────

    @Test
    void aMovedFileNamedByItsNewPathAloneIsCommittedAsAMove() throws Exception {
        git(repo, "mv", "NOTES.md", "docs-notes.md");
        // the changes answer gives the new path, and the old one beside it; the page sends the new one
        RepoChanges listed = new WorkspaceChanges(useCase, new ProcessGitCliAdapter("")).changes(List.of("checkout"), false)
                .block().repos().get(0);
        assertThat(listed.files()).hasSize(1);
        assertThat(listed.files().get(0).path()).isEqualTo("docs-notes.md");
        assertThat(listed.files().get(0).from()).isEqualTo("NOTES.md");

        PullRequestStep step = pulls.commit("checkout", BRANCH, "Move the notes", List.of("docs-notes.md")).block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        // one move, not a file that only appeared
        assertThat(out(repo, "show", "--name-status", "-M", "--format=", "HEAD")).isEqualTo("R100\tNOTES.md\tdocs-notes.md\n");
        assertThat(run(repo, "cat-file", "-e", "HEAD:NOTES.md").succeeded()).isFalse();
        assertThat(out(repo, "status", "--porcelain")).isEmpty();
        assertThat(step.plan().changedFiles()).isZero();
    }

    @Test
    void aMoveThatWasNotChosenStaysAsItIsWhileAnotherFileIsCommitted() throws Exception {
        git(repo, "mv", "NOTES.md", "docs-notes.md");
        fix();

        PullRequestStep step = pulls.commit("checkout", BRANCH, "Only the README", List.of("README.md")).block();

        assertThat(step.done()).isTrue();
        assertThat(out(repo, "show", "--name-status", "--format=", "HEAD")).isEqualTo("M\tREADME.md\n");
        assertThat(out(repo, "status", "--porcelain")).isEqualTo(" M config/application.yml\nR  NOTES.md -> docs-notes.md\n");
    }

    @Test
    void whatAnAgentStagedAndThePersonDidNotChooseStaysStagedAndOutOfTheCommit() throws Exception {
        fix();
        // an agent ran git add on its own: a new file, a deleted one and an edited one are in the index
        Files.writeString(repo.resolve("scratch.txt"), "an agent's scratch file\n");
        git(repo, "rm", "-q", "NOTES.md");
        git(repo, "add", "scratch.txt", "config/application.yml");
        String index = out(repo, "diff", "--cached", "--name-status");
        assertThat(index).isEqualTo("D\tNOTES.md\nM\tconfig/application.yml\nA\tscratch.txt\n");

        PullRequestStep step = pulls.commit("checkout", BRANCH, "Only the README", List.of("README.md")).block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        assertThat(out(repo, "show", "--name-status", "--format=", "HEAD")).isEqualTo("M\tREADME.md\n");
        // the index holds what it held, and none of it was committed
        assertThat(out(repo, "diff", "--cached", "--name-status")).isEqualTo(index);
        assertThat(step.plan().changedFiles()).isEqualTo(3);

        // chosen later, they go in, each for what it is
        PullRequestStep rest = pulls.commit("checkout", BRANCH, "The rest", List.of("NOTES.md", "scratch.txt")).block();
        assertThat(rest.done()).isTrue();
        assertThat(out(repo, "show", "--name-status", "--format=", "HEAD")).isEqualTo("D\tNOTES.md\nA\tscratch.txt\n");
        assertThat(out(repo, "status", "--porcelain")).isEqualTo("M  config/application.yml\n");
    }

    @Test
    void aFileStagedInPartIsCommittedAsItIsOnDiskNow() throws Exception {
        Files.writeString(repo.resolve("README.md"), "# checkout\n\nstaged version\n");
        git(repo, "add", "README.md");
        Files.writeString(repo.resolve("README.md"), "# checkout\n\nPricing is reached on port 8081.\n");

        PullRequestStep step = pulls.commit("checkout", BRANCH, "The README as it is", List.of("README.md")).block();

        assertThat(step.done()).isTrue();
        assertThat(out(repo, "show", "HEAD:README.md")).isEqualTo("# checkout\n\nPricing is reached on port 8081.\n");
        assertThat(out(repo, "status", "--porcelain")).isEmpty();
    }

    @Test
    void aFileThatWasStagedAndIsGoneAgainLeavesNothingToCommitAndSaysSo() throws Exception {
        Files.writeString(repo.resolve("scratch.txt"), "staged, then deleted\n");
        git(repo, "add", "scratch.txt");
        Files.delete(repo.resolve("scratch.txt"));
        fix();

        // beside a file that does have something, the commit is made of that one
        PullRequestStep both = pulls.commit("checkout", BRANCH, "The README", List.of("scratch.txt", "README.md")).block();
        assertThat(both.problem()).isNull();
        assertThat(both.done()).isTrue();
        assertThat(out(repo, "show", "--name-status", "--format=", "HEAD")).isEqualTo("M\tREADME.md\n");
        assertThat(out(repo, "status", "--porcelain")).isEqualTo(" M config/application.yml\n");

        // by itself there is nothing of it to commit
        Files.writeString(repo.resolve("scratch.txt"), "staged, then deleted\n");
        git(repo, "add", "scratch.txt");
        Files.delete(repo.resolve("scratch.txt"));
        PullRequestStep alone = pulls.commit("checkout", BRANCH, "Nothing", List.of("scratch.txt")).block();
        assertThat(alone.done()).isFalse();
        assertThat(alone.problem()).isEqualTo("The chosen files are as the last commit has them by now, so there is nothing"
                + " of them to commit. Refresh the list of changes.");
        assertThat(alone.output()).isNull();
        assertThat(out(repo, "log", "--oneline", BRANCH)).hasLineCount(2);
    }

    @Test
    void afterThePushMoreChangesAreCommittedOntoTheSameBranchUnderItsName() throws Exception {
        asIfOn("https://github.example.com/acme/checkout.git");
        fix();
        pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();
        PullRequestPlan pushed = pulls.push("checkout").block().plan();
        // where the page stands when it shows the commit step again: files changed, nothing to push
        assertThat(pushed.ownBranch()).isTrue();
        assertThat(pushed.pushed()).isTrue();
        assertThat(pushed.unpushed()).isZero();
        assertThat(pushed.changedFiles()).isEqualTo(1);
        assertThat(pushed.url()).isNotNull();
        String onServer = out(server, "rev-parse", "refs/heads/" + BRANCH).strip();

        PullRequestStep step = pulls.commit("checkout", BRANCH, "And the config", List.of("config/application.yml")).block();

        assertThat(step.problem()).isNull();
        assertThat(step.done()).isTrue();
        assertThat(current()).isEqualTo(BRANCH);
        PullRequestPlan plan = step.plan();
        assertThat(plan.ownBranch()).isTrue();
        assertThat(plan.base()).isEqualTo("main");
        assertThat(plan.pushed()).isTrue();
        // only the new commit waits for a push
        assertThat(plan.unpushed()).isEqualTo(1);
        assertThat(plan.commits()).extracting(Commit::subject).containsExactly("And the config");
        assertThat(plan.changedFiles()).isZero();
        // the request is still the one that was opened: same address, named after the first commit
        assertThat(plan.title()).isEqualTo("Point checkout at port 8081");
        assertThat(plan.url()).isEqualTo(pushed.url());
        // nothing went out with the commit
        assertThat(out(server, "rev-parse", "refs/heads/" + BRANCH).strip()).isEqualTo(onServer);
        // the branch still follows its own on the server, and main did not move
        assertThat(out(repo, "rev-parse", "--abbrev-ref", BRANCH + "@{upstream}").strip()).isEqualTo("origin/" + BRANCH);
        assertThat(out(repo, "log", "--oneline", "main")).hasLineCount(1);

        PullRequestStep again = pulls.push("checkout").block();
        assertThat(again.done()).isTrue();
        assertThat(again.plan().unpushed()).isZero();
        assertThat(out(server, "log", "--format=%s", BRANCH)).isEqualTo("And the config\nPoint checkout at port 8081\nFirst commit\n");
    }

    @Test
    void aProblemIsASentenceForThePersonAndGitsOwnLinesAreKeptBesideIt() throws Exception {
        fix();
        ProcessRunner.Output broken = new ProcessRunner.Output(128, "",
                "error: bad signature 0x00000000\nfatal: index file corrupt\n", false, false);

        // git cannot say where the repository stands
        WorkspacePullRequests unreadable = new WorkspacePullRequests(useCase, answering("status", broken));
        PullRequestPlan plan = unreadable.plan("checkout").block();
        PullRequestStep commit = unreadable.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();
        PullRequestStep push = unreadable.push("checkout").block();
        String sentence = "git could not read checkout. In Terminal, in its folder, run: git status and see what it says.";
        assertThat(plan.problem()).isEqualTo(sentence);
        assertThat(commit.done()).isFalse();
        assertThat(commit.problem()).isEqualTo(sentence);
        assertThat(commit.output()).isEqualTo("error: bad signature 0x00000000\nfatal: index file corrupt");
        assertThat(push.done()).isFalse();
        assertThat(push.problem()).isEqualTo(sentence);
        assertThat(push.output()).isEqualTo(commit.output());

        // git cannot say whether the name is taken
        PullRequestStep unlisted = new WorkspacePullRequests(useCase, answering("for-each-ref", broken))
                .commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();
        assertThat(unlisted.done()).isFalse();
        assertThat(unlisted.problem()).isEqualTo("git could not check whether a branch named " + BRANCH
                + " is there already. Try again. What git said is below.");
        assertThat(unlisted.output()).isEqualTo(commit.output());
        assertThat(current()).isEqualTo("main");

        // git cannot make the branch
        PullRequestStep unmade = new WorkspacePullRequests(useCase, answering("switch", new ProcessRunner.Output(128, "",
                "fatal: cannot lock ref 'refs/heads/" + BRANCH + "': Unable to create lock\n", false, false)))
                .commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();
        assertThat(unmade.done()).isFalse();
        assertThat(unmade.problem()).isEqualTo("git could not make the branch " + BRANCH + ". Nothing was changed. What git said is below.");
        assertThat(unmade.output()).startsWith("fatal: cannot lock ref");
        // and the note of where it would have started is taken back
        assertThat(run(repo, "config", "--get-regexp", "triage").stdout()).isEmpty();
        assertThat(unmade.plan().ownBranch()).isFalse();

        // git cannot be run at all
        PullRequestStep unrun = new WorkspacePullRequests(useCase, new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return Optional.of("git");
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                return Mono.error(new java.io.UncheckedIOException(new java.io.IOException("error=13, Permission denied")));
            }
        }).commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();
        assertThat(unrun.done()).isFalse();
        assertThat(unrun.problem()).isEqualTo("git could not be run just now. Try again.");
        assertThat(unrun.output()).isNull();
        assertThat(unrun.plan().problem()).isEqualTo("git could not be run just now. Try again.");

        for (String problem : List.of(plan.problem(), commit.problem(), push.problem(), unlisted.problem(), unmade.problem(), unrun.problem())) {
            assertThat(problem).doesNotContain("fatal:").doesNotContain("error:").doesNotContain("\n").doesNotContain("0x").endsWith(".");
        }
    }

    @Test
    void saysSoWhenTheCommitsMovedButTheStartedBranchCouldNotBeSetBack() throws Exception {
        fix();
        git(repo, "commit", "-q", "-am", "Agent: point checkout at port 8081");
        String agentCommit = out(repo, "rev-parse", "HEAD").strip();
        GitCliPort real = new ProcessGitCliAdapter("");
        WorkspacePullRequests stuck = new WorkspacePullRequests(useCase, new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return real.binary();
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                return args.contains("--no-track")
                        ? Mono.just(new ProcessRunner.Output(128, "", "fatal: cannot lock ref 'refs/heads/main'\n", false, false))
                        : real.run(directory, args, timeout);
            }
        });

        PullRequestStep step = stuck.commit("checkout", BRANCH, null, List.of()).block();

        // the step is done: the commits are on the new branch, and nothing was lost
        assertThat(step.done()).isTrue();
        assertThat(step.problem()).isEqualTo("The commits are on " + BRANCH + " now. main still holds them too, because git"
                + " could not set it back to origin/main. What git said is below.");
        assertThat(step.output()).isEqualTo("fatal: cannot lock ref 'refs/heads/main'");
        assertThat(current()).isEqualTo(BRANCH);
        assertThat(out(repo, "rev-parse", BRANCH).strip()).isEqualTo(agentCommit);
        assertThat(out(repo, "rev-parse", "main").strip()).isEqualTo(agentCommit);
        assertThat(step.plan().ownBranch()).isTrue();
        assertThat(step.plan().unpushed()).isEqualTo(1);
    }

    @Test
    void everyRefusalIsOneSentenceWithNothingOfGitsInIt() throws Exception {
        fix();
        git(repo, "branch", "triage/taken-here");
        List<PullRequestStep> refusals = List.of(
                pulls.commit("nope", BRANCH, MESSAGE, List.of("README.md")).block(),
                pulls.commit("checkout", "a..b", MESSAGE, List.of("README.md")).block(),
                pulls.commit("checkout", "-x", MESSAGE, List.of("README.md")).block(),
                pulls.commit("checkout", "main", MESSAGE, List.of("README.md")).block(),
                pulls.commit("checkout", "triage/taken-here", MESSAGE, List.of("README.md")).block(),
                pulls.commit("checkout", BRANCH, " ", List.of("README.md")).block(),
                pulls.commit("checkout", BRANCH, MESSAGE, List.of("../x")).block(),
                pulls.commit("checkout", BRANCH, MESSAGE, List.of(".git/config")).block(),
                pulls.commit("checkout", BRANCH, MESSAGE, List.of("NOTES.md")).block(),
                pulls.commit("checkout", BRANCH, MESSAGE, List.of()).block(),
                pulls.push("checkout").block(),
                pulls.push("nope").block());
        for (PullRequestStep refusal : refusals) {
            assertThat(refusal.done()).isFalse();
            assertThat(refusal.problem()).isNotBlank().doesNotContain("\n").doesNotContain("fatal:").doesNotContain("error:")
                    .doesNotContain("usage:").endsWith(".");
            // nothing was run that could have printed anything
            assertThat(refusal.output()).isNull();
        }
        assertThat(current()).isEqualTo("main");
    }

    // ── one job at a time ────────────────────────────────────────────────────

    @Test
    void waitsItsTurnBehindOtherGitWorkInTheSameRepository() throws Exception {
        fix();
        CompletableFuture<PullRequestStep> commit;
        // what a pull of this repository holds while it runs
        synchronized (useCase.lockFor(repo)) {
            commit = pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).toFuture();
            Thread.sleep(700);
            assertThat(commit).isNotDone();
            assertThat(current()).isEqualTo("main");
            // reading where it stands waits for nobody
            assertThat(pulls.plan("checkout").block(Duration.ofSeconds(20)).branch()).isEqualTo("main");
        }
        assertThat(commit.get(30, TimeUnit.SECONDS).done()).isTrue();
    }

    // ── what the changes say about it ────────────────────────────────────────

    @Test
    void theChangesSayWhetherTheBranchIsItsOwnAndWhatAPushWouldSend() throws Exception {
        WorkspaceChanges changes = new WorkspaceChanges(useCase, new ProcessGitCliAdapter(""));
        fix();

        RepoChanges started = changes.changes(List.of("checkout"), false).block().repos().get(0);
        assertThat(started.ownBranch()).isFalse();
        assertThat(started.unpushed()).isZero();
        assertThat(started.files()).hasSize(2);

        pulls.commit("checkout", BRANCH, MESSAGE, List.of("README.md")).block();
        RepoChanges committed = changes.changes(List.of("checkout"), false).block().repos().get(0);
        assertThat(committed.branch()).isEqualTo(BRANCH);
        assertThat(committed.ownBranch()).isTrue();
        assertThat(committed.unpushed()).isEqualTo(1);
        assertThat(committed.files()).hasSize(1);
        // no upstream yet, so what git itself calls "ahead" is not known
        assertThat(committed.ahead()).isNull();

        pulls.push("checkout").block();
        RepoChanges pushed = changes.changes(List.of("checkout"), true).block().repos().get(0);
        assertThat(pushed.ownBranch()).isTrue();
        assertThat(pushed.unpushed()).isZero();
        assertThat(pushed.ahead()).isZero();

        // a commit made by hand on a branch that is not the app's counts against its upstream
        git(repo, "checkout", "-q", "main");
        git(repo, "commit", "-q", "-am", "By hand on main");
        RepoChanges byHand = changes.changes(List.of("checkout", "nope"), false).block().repos().get(0);
        assertThat(byHand.ownBranch()).isFalse();
        assertThat(byHand.unpushed()).isEqualTo(1);
        RepoChanges nope = changes.changes(List.of("nope"), false).block().repos().get(0);
        assertThat(nope.unpushed()).isZero();
        assertThat(nope.ownBranch()).isFalse();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** What an agent would do: point checkout at the new port, in two files. */
    private void fix() throws Exception {
        Files.writeString(repo.resolve("README.md"), "# checkout\n\nPricing is reached on port 8081.\n");
        Files.writeString(repo.resolve("config/application.yml"), "pricing:\n  url: http://pricing-service:8081\n");
    }

    private String current() throws Exception {
        return out(repo, "branch", "--show-current").strip();
    }

    /**
     * Makes the repository look as if it were cloned from a server at this address, while git
     * still talks to the folder that stands in for it.
     */
    private void asIfOn(String url) throws Exception {
        git(repo, "remote", "set-url", "origin", url);
        git(repo, "config", "url.file://" + server + ".insteadOf", url);
    }

    /** What the server prints at the end of a push, each line after git's own "remote: ". */
    private void serverSays(String... lines) throws Exception {
        Path hook = server.resolve(".git/hooks/post-receive");
        Files.createDirectories(hook.getParent());
        StringBuilder script = new StringBuilder("#!/bin/sh\ncat >/dev/null\n");
        for (String line : lines) {
            script.append("echo \"").append(line.replace("\"", "\\\"")).append("\"\n");
        }
        Files.writeString(hook, script.toString());
        Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /** The real git with these settings put before every command, as if they were the person's own. */
    private static GitCliPort withSettings(String... settings) {
        GitCliPort real = new ProcessGitCliAdapter("");
        return new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return real.binary();
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                List<String> all = new ArrayList<>();
                for (String setting : settings) {
                    all.addAll(List.of("-c", setting));
                }
                all.addAll(args);
                return real.run(directory, all, timeout);
            }
        };
    }

    /** The real git, but for the one command named, which ends the way it is told to. */
    private static GitCliPort answering(String verb, ProcessRunner.Output answer) {
        GitCliPort real = new ProcessGitCliAdapter("");
        return new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return real.binary();
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                return args.contains(verb) ? Mono.just(answer) : real.run(directory, args, timeout);
            }
        };
    }

    /** A push that ends the way a server or a network would end it; everything else is the real git. */
    private PullRequestStep pushAnswering(ProcessRunner.Output answer) {
        GitCliPort real = new ProcessGitCliAdapter("");
        return new WorkspacePullRequests(useCase, new GitCliPort() {
            @Override
            public Optional<String> binary() {
                return real.binary();
            }

            @Override
            public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
                return args.contains("push") ? Mono.just(answer) : real.run(directory, args, timeout);
            }
        }).push("checkout").block();
    }

    private static String out(Path directory, String... args) throws Exception {
        ProcessRunner.Output output = run(directory, args);
        assertThat(output.succeeded()).as("git %s: %s", String.join(" ", args), output.stderr()).isTrue();
        return output.stdout();
    }

    private static void git(Path directory, String... args) throws Exception {
        out(directory, args);
    }

    private static ProcessRunner.Output run(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        return ProcessRunner.run(command, directory, Map.of(), Duration.ofSeconds(30));
    }
}
