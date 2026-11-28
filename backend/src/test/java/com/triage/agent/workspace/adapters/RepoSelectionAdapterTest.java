package com.triage.agent.workspace.adapters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.triage.agent.workspace.adapters.inbound.RepoSelectionAdapter;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import reactor.core.publisher.Mono;

class RepoSelectionAdapterTest {

    private final List<Repo> repos = List.of(
            new Repo("checkout", "/w/checkout", "https://git.example/shop/checkout.git", "git.example", "release/1.4",
                    "1a2b3c4d5e6f7a8b9c0d", "2026-11-27T10:00:00Z", "Point pricing at the \"new\" service", "origin/release/1.4", 0, 0, 0, null),
            new Repo("pricing", "/w/pricing", null, null, null, "abc1234", null, null, null, null, 3, 2, null),
            new Repo("web", "/w/web", null, null, "main", null, null, null, null, null, null, 1, null));

    private final RepoSelectionAdapter adapter = new RepoSelectionAdapter(new WorkspaceInboundPort() {
        @Override
        public Path directory() {
            return Path.of("/w");
        }

        @Override
        public Mono<WorkspaceStatus> status() {
            return Mono.just(new WorkspaceStatus("/w", true, "/usr/bin/git", "2.43.0", "https://github.com", List.of(), repos, null));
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
    });

    @Test
    void tellsTheModelWhereEachPickedRepositoryStands() {
        String text = adapter.describe(List.of("pricing", "checkout", "web")).block();

        assertThat(adapter.kind()).isEqualTo("repos");
        assertThat(text).startsWith("The user picked these repositories for this session.").containsSubsequence(
                "- pricing: folder pricing, no branch checked out, at commit abc1234, 3 commits behind its remote, with uncommitted changes in 2 files\n",
                "- checkout: folder checkout, branch release/1.4, at commit 1a2b3c4d5e \"Point pricing at the 'new' service\"\n",
                "- web: folder web, branch main, with uncommitted changes in 1 file\n",
                "pass its folder name as cwd");
        // where it was cloned from is nothing the model needs
        assertThat(text).doesNotContain("git.example");
    }

    @Test
    void refusesARepositoryThatIsNotInTheWorkspace() {
        assertThatThrownBy(() -> adapter.describe(List.of("checkout", "billing")).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("The repository billing is not in the workspace. Add it again, or take it out of the selection.");
    }
}
