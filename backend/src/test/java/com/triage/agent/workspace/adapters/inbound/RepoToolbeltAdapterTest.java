package com.triage.agent.workspace.adapters.inbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import reactor.core.publisher.Mono;

class RepoToolbeltAdapterTest {

    private static final Repo CHECKOUT = new Repo("checkout", "/ws/checkout", "https://github.com/acme/checkout.git",
            "github.com", "main", "1a2b3c4", "2026-11-20T10:00:00+00:00", "Fix the readiness probe", "origin/main", 0, 3, 0,
            null);
    private static final Repo PRICING = new Repo("pricing", "/ws/pricing", null, null, null, null, null, null, null, null,
            null, 2, null);

    private StubWorkspace workspace;
    private RepoToolbeltAdapter adapter;

    @BeforeEach
    void setUp() {
        workspace = new StubWorkspace();
        adapter = new RepoToolbeltAdapter(workspace);
    }

    @Test
    void offersTwoToolsAndTakesPartInAll() {
        assertThat(adapter.id()).isEqualTo("repos");
        assertThat(adapter.tools()).extracting(ToolDefinition::name).containsExactly("list_repos", "use_repo");
        assertThat(adapter.inAll()).isTrue();
        assertThat(adapter.workFolder()).isEqualTo("/ws");
    }

    @Test
    void hasNoWorkFolderWhenTheWorkspaceCannotBeCreated() {
        workspace.directoryError = new IllegalStateException("read-only disk");

        assertThat(adapter.workFolder()).isNull();
    }

    @Test
    void listingAndReusingNeverAsk() {
        workspace.plan = new RepoPlan("checkout", true, null, true);

        assertThat(adapter.risk("list_repos", Map.of())).isEqualTo(ToolRisk.none());
        assertThat(adapter.risk("use_repo", Map.of("repo", "checkout"))).isEqualTo(ToolRisk.none());
    }

    @Test
    void cloningFromAKnownHostDoesNotAskButANewHostAlwaysDoes() {
        workspace.plan = new RepoPlan("pricing", false, "github.com", true);
        assertThat(adapter.risk("use_repo", Map.of("repo", "acme/pricing"))).isEqualTo(ToolRisk.none());

        workspace.plan = new RepoPlan("x", false, "git.attacker.example", false);
        ToolRisk risk = adapter.risk("use_repo", Map.of("repo", "https://git.attacker.example/a/x.git"));
        // always_ask: auto-run must not approve it
        assertThat(risk.level()).isEqualTo(ToolRisk.ALWAYS_ASK);
        assertThat(risk.reason()).isEqualTo("It clones from git.attacker.example, which this workspace has not used before");
    }

    @Test
    void aReferenceThatCannotBeReadNeedsNoApprovalBecauseNothingWillRun() {
        workspace.planError = new IllegalArgumentException("not a repository");

        assertThat(adapter.risk("use_repo", Map.of("repo", "--evil"))).isEqualTo(ToolRisk.none());
        assertThat(adapter.risk("use_repo", null)).isEqualTo(ToolRisk.none());
    }

    @Test
    void listsTheWorkspaceForTheModel() {
        workspace.status = statusOf(List.of(CHECKOUT, PRICING));

        ToolOutput output = adapter.call("list_repos", Map.of()).block();

        assertThat(output.outcome()).isEqualTo(ToolOutput.OK);
        assertThat(output.content()).isEqualTo("""
                Workspace folder: /ws
                2 repositories:
                - checkout: branch main at 1a2b3c4 "Fix the readiness probe" (2026-11-20), no uncommitted changes, \
                3 behind origin/main; origin https://github.com/acme/checkout.git
                - pricing: no branch checked out, no commits yet, 2 uncommitted changes""");
    }

    @Test
    void saysSoWhenTheWorkspaceIsEmpty() {
        workspace.status = statusOf(List.of());

        assertThat(adapter.call("list_repos", null).block().content())
                .isEqualTo("Workspace folder: /ws\nThere are no repositories in it yet. use_repo clones one into it.");
    }

    @Test
    void usesARepositoryAndTellsTheModelWhereItIs() {
        workspace.result = new RepoResult(CHECKOUT, true, List.of("Cloned from https://github.com/acme/checkout.git just now."), true);

        ToolOutput output = adapter.call("use_repo", Map.of("repo", "acme/checkout", "branch", "main", "update", true)).block();

        assertThat(workspace.used).containsExactly("acme/checkout|main|true");
        assertThat(output.outcome()).isEqualTo(ToolOutput.OK);
        assertThat(output.content()).startsWith("Repository checkout was cloned.\nFolder: /ws/checkout\n")
                .contains("Origin: https://github.com/acme/checkout.git")
                .endsWith("Cloned from https://github.com/acme/checkout.git just now.");
    }

    @Test
    void acceptsTheNamesModelsUseInsteadOfRepo() {
        workspace.result = new RepoResult(CHECKOUT, false, List.of(), true);

        adapter.call("use_repo", Map.of("url", "https://github.com/acme/checkout.git")).block();
        adapter.call("use_repo", Map.of("name", "checkout", "update", "true")).block();

        assertThat(workspace.used).containsExactly("https://github.com/acme/checkout.git|null|false", "checkout|null|true");
    }

    @Test
    void aPartlyDoneRequestIsMarkedFailedSoTheModelNotices() {
        workspace.result = new RepoResult(CHECKOUT, false,
                List.of("Already in the workspace, so it was not cloned again.", "Not switched to feature: there are uncommitted changes on main."), false);

        ToolOutput output = adapter.call("use_repo", Map.of("repo", "checkout", "branch", "feature")).block();

        assertThat(output.outcome()).isEqualTo(ToolOutput.FAILED);
        assertThat(output.content()).contains("Repository checkout is ready.").contains("Not switched to feature")
                .endsWith("Not everything that was asked for could be done; see above.");
    }

    @Test
    void whatGitRefusesComesBackAsAFailedResultNotAnError() {
        workspace.useError = new IllegalStateException("Could not reach git.example.com. Check the network or VPN.");
        assertThat(adapter.call("use_repo", Map.of("repo", "a/b")).block())
                .isEqualTo(ToolOutput.failed("Could not reach git.example.com. Check the network or VPN."));

        workspace.useError = new IllegalArgumentException("Name a repository");
        assertThat(adapter.call("use_repo", Map.of()).block().outcome()).isEqualTo(ToolOutput.FAILED);
    }

    @Test
    void tellsTheModelWhereRepositoriesLiveAndWhatIsThere() {
        String text = RepoToolbeltAdapter.instructionsFor(statusOf(List.of(CHECKOUT, PRICING)));

        assertThat(text).contains("one workspace folder, /ws,")
                .contains("Never run git clone yourself")
                .contains("pass that repository's folder name as cwd")
                .endsWith("In the workspace now:\n- checkout (main)\n- pricing");
        assertThat(RepoToolbeltAdapter.instructionsFor(statusOf(List.of()))).contains("The workspace is empty.");
        assertThat(RepoToolbeltAdapter.instructionsFor(new WorkspaceStatus("/ws", false, null, null, "https://github.com",
                List.of(), List.of(), "git was not found"))).contains("git is not installed");
    }

    private static WorkspaceStatus statusOf(List<Repo> repos) {
        return new WorkspaceStatus("/ws", true, "/usr/bin/git", "2.43.0", "https://github.com", List.of("github.com"), repos, null);
    }

    private static final class StubWorkspace implements WorkspaceInboundPort {
        WorkspaceStatus status = statusOf(List.of());
        RepoPlan plan;
        RepoResult result;
        RuntimeException directoryError;
        RuntimeException planError;
        RuntimeException useError;
        final List<String> used = new ArrayList<>();

        @Override
        public Path directory() {
            if (directoryError != null) {
                throw directoryError;
            }
            return Path.of("/ws");
        }

        @Override
        public Mono<WorkspaceStatus> status() {
            return Mono.just(status);
        }

        @Override
        public RepoPlan plan(String reference) {
            if (planError != null) {
                throw planError;
            }
            return plan;
        }

        @Override
        public Mono<RepoResult> use(String reference, String branch, boolean update) {
            used.add(reference + "|" + branch + "|" + update);
            return useError != null ? Mono.error(useError) : Mono.just(result);
        }

        @Override
        public Mono<RepoBranches> branches(String name, boolean refresh) {
            return Mono.error(new UnsupportedOperationException());
        }
    }
}
