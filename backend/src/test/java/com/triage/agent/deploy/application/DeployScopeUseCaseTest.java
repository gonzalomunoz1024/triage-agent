package com.triage.agent.deploy.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.LoginResult;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.deploy.domain.DeployScope;
import com.triage.agent.deploy.ports.inbound.DeployScopeInboundPort.Query;
import com.triage.agent.deploy.ports.outbound.HelmPort;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import reactor.core.publisher.Mono;

class DeployScopeUseCaseTest {

    @TempDir
    Path workspaceDir;

    private final List<Repo> repos = new ArrayList<>();
    private final List<String> used = new CopyOnWriteArrayList<>();
    private DeployScopeUseCase useCase;

    @BeforeEach
    void setUp() throws IOException {
        repos.add(repo("App-123-studio-bff", "https://github.example/tap/App-123-studio-bff.git"));
        Path cd = workspaceDir.resolve("App-123-studio-bff-cd");
        write(cd, "k8s-cd/charts/Chart.yaml", "name: common\n");
        write(cd, "k8s-cd/charts/templates/deployment.yaml",
                "kind: Deployment\nmetadata:\n  name: {{ .Release.Name }}\n");
        write(cd, "k8s-cd/releases/test/uat/east/values.yaml", "namespace: tap-uat\nclusterURL: east.example.test\n");
        write(cd, "k8s-cd/releases/test/uat/west/values.yaml", "namespace: tap-uat\nclusterURL: west.example.test\n");
        write(cd, "k8s-cd/releases/dev/Dev/east/values.yaml", "namespace: tap-dev\nclusterURL: east.example.test\n");
        useCase = new DeployScopeUseCase(workspace(), clusters(), HelmPort.NONE);
    }

    @Test
    void clonesTheDeployRepositoryNextToTheCodeRepositoryAndReadsTheRelease() {
        DeployScope scope = useCase.scope(new Query(List.of("tap/App-123-studio-bff"), "tap-uat", "east", null)).block();

        // not in the workspace yet: cloned from the same server and owner as the code repository
        assertThat(used).containsExactly("https://github.example/tap/App-123-studio-bff-cd.git");
        assertThat(scope.deployRepos()).singleElement().satisfies(repo -> {
            assertThat(repo.name()).isEqualTo("App-123-studio-bff-cd");
            assertThat(repo.forRepo()).isEqualTo("tap/App-123-studio-bff");
        });
        // only the release on the cluster of that login
        assertThat(scope.releases()).singleElement().satisfies(release -> {
            assertThat(release.valuesFile()).isEqualTo("k8s-cd/releases/test/uat/east/values.yaml");
            assertThat(release.workloads()).containsExactly("deployment/studio-bff");
        });
        assertThat(scope.workloads()).containsExactly("deployment/studio-bff");
        assertThat(scope.notes()).isEmpty();
    }

    @Test
    void bringsADeployRepositoryThatIsAlreadyHereUpToDate() {
        repos.add(repo("App-123-studio-bff-cd", "https://github.example/tap/App-123-studio-bff-cd.git"));

        useCase.scope(new Query(List.of("App-123-studio-bff-cd"), "tap-uat", "east", null)).block();

        assertThat(used).containsExactly("App-123-studio-bff-cd");
    }

    @Test
    void takesThePickedReleaseAsItIs() {
        DeployScope scope = useCase.scope(new Query(List.of("App-123-studio-bff"), null, "east",
                "k8s-cd/releases/test/uat/west/values.yaml")).block();

        assertThat(scope.releases()).extracting(DeployScope.Release::valuesFile)
                .containsExactly("k8s-cd/releases/test/uat/west/values.yaml");
    }

    @Test
    void withNoNamespaceTakesEveryReleaseOnTheCluster() {
        DeployScope scope = useCase.scope(new Query(List.of("App-123-studio-bff"), null, "east", null)).block();

        assertThat(scope.releases()).extracting(DeployScope.Release::namespace).containsExactly("tap-dev", "tap-uat");
    }

    @Test
    void saysWhenNoReleaseGoesToTheNamespace() {
        DeployScope scope = useCase.scope(new Query(List.of("App-123-studio-bff"), "someone-else", "east", null))
                .block();

        assertThat(scope.found()).isFalse();
        assertThat(scope.notes()).containsExactly(
                "No release in App-123-studio-bff-cd deploys to namespace someone-else on this cluster.");
    }

    @Test
    void saysWhenTheDeployRepositoryCannotBeFetched() {
        DeployScope scope = useCase.scope(new Query(List.of("local/unknown"), "tap-uat", "east", null)).block();

        assertThat(scope.found()).isFalse();
        assertThat(scope.notes()).singleElement().asString().contains("unknown-cd", "Repositories button");
    }

    @Test
    void namesTheComponentTheWayTheFirmDoes() {
        assertThat(DeployScopeUseCase.component("App-123-studio-bff-cd")).isEqualTo("studio-bff");
        assertThat(DeployScopeUseCase.component("checkout-cd")).isEqualTo("checkout");
        assertThat(DeployScopeUseCase.deployNames(List.of("acme/checkout", "acme/checkout-cd", "App-9-x")))
                .containsOnlyKeys("checkout-cd", "App-9-x-cd");
    }

    private Repo repo(String name, String origin) {
        return new Repo(name, workspaceDir.resolve(name).toString(), origin, "github.example", "main", "abc", null,
                null, null, 0, 0, 0, null);
    }

    private static void write(Path root, String path, String text) throws IOException {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    private WorkspaceInboundPort workspace() {
        return new WorkspaceInboundPort() {
            @Override
            public Path directory() {
                return workspaceDir;
            }

            @Override
            public Mono<WorkspaceStatus> status() {
                return Mono.just(new WorkspaceStatus(workspaceDir.toString(), true, "git", "2.44", null, List.of(),
                        List.copyOf(repos), null));
            }

            @Override
            public RepoPlan plan(String reference) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Mono<RepoResult> use(String reference, String branch, boolean update) {
                used.add(reference);
                String name = reference.replaceFirst("\\.git$", "").replaceFirst(".*/", "");
                if (!Files.isDirectory(workspaceDir.resolve(name))) {
                    return Mono.error(new IllegalStateException("git could not fetch " + name));
                }
                return Mono.just(new RepoResult(repo(name, reference), true, List.of(), true));
            }

            @Override
            public Mono<RepoBranches> branches(String name, boolean refresh) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static ClusterInboundPort clusters() {
        return new ClusterInboundPort() {
            @Override
            public Mono<ClusterStatus> status(boolean checkLogins) {
                return Mono.just(new ClusterStatus(true, "oc", "4.18", "east", List.of(
                        new ClusterContext("east", "https://api.east.example.test:6443", null, true, "unknown", null),
                        new ClusterContext("west", "https://api.west.example.test:6443", null, false, "unknown",
                                null)), null));
            }

            @Override
            public Mono<OcOutcome> runReadOnly(List<String> args) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Mono<LoginResult> login(String input) {
                throw new UnsupportedOperationException();
            }
        };
    }
}
