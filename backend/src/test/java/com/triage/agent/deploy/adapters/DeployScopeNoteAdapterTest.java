package com.triage.agent.deploy.adapters;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.triage.agent.deploy.adapters.inbound.DeployScopeNoteAdapter;
import com.triage.agent.deploy.domain.DeployEnvironment;
import com.triage.agent.deploy.domain.DeployScope;
import com.triage.agent.deploy.ports.inbound.DeployScopeInboundPort;

import reactor.core.publisher.Mono;

class DeployScopeNoteAdapterTest {

    private final List<DeployScopeInboundPort.Query> asked = new ArrayList<>();

    private final DeployScopeNoteAdapter adapter = new DeployScopeNoteAdapter(new DeployScopeInboundPort() {
        @Override
        public Mono<DeployScope> scope(Query query) {
            asked.add(query);
            if ("east".equals(query.context())) {
                return Mono.just(new DeployScope(List.of(
                        new DeployScope.Release("App-1-checkout-cd", "k8s-cd/releases/prod/east/values.yaml", "shop",
                                "https://api.east.example:6443", List.of("deployment/checkout", "deployment/checkout-worker"),
                                "rendered with helm"),
                        new DeployScope.Release("App-1-checkout-cd", "k8s-cd/releases/prod/east-batch/values.yaml", "batch",
                                "https://api.east.example:6443", List.of(), "read from the chart")), List.of(), List.of()));
            }
            return Mono.just(DeployScope.empty("No release of App-1-checkout-cd goes to the cluster of " + query.context() + "."));
        }

        @Override
        public List<DeployEnvironment> releases(Path checkout) {
            return List.of();
        }
    });

    @Test
    void namesTheDeploymentsOnEachClusterAndKeepsLogsToTheirPods() {
        String text = adapter.describe(List.of("App-1-checkout"), List.of("east", "west")).block();

        assertThat(asked).extracting(DeployScopeInboundPort.Query::context).containsExactly("east", "west");
        assertThat(asked).allSatisfy(query -> {
            assertThat(query.namespace()).isNull();
            assertThat(query.valuesFile()).isNull();
            assertThat(query.repos()).containsExactly("App-1-checkout");
        });
        assertThat(text).startsWith("""
                On --context east, the picked repositories are deployed as:
                - namespace shop: deployment/checkout, deployment/checkout-worker (from App-1-checkout-cd, \
                k8s-cd/releases/prod/east/values.yaml)
                On --context west, no deployments of the picked repositories were found.
                Read logs only from the pods of these workloads""");
        // a release without workloads says nothing; the API URLs stay out
        assertThat(text).doesNotContain("batch").doesNotContain("api.east.example")
                .contains("oc logs deployment/<name>", "Never read the logs of other pods", "ask the user")
                .endsWith("Why: No release of App-1-checkout-cd goes to the cluster of west.");
    }

    @Test
    void whenNothingIsFoundTheModelIsToldWhySoItCanAsk() {
        String text = adapter.describe(List.of("App-1-checkout"), List.of("west")).block();

        assertThat(text).isEqualTo("""
                On --context west, no deployments of the picked repositories were found.
                So the app cannot say which pods are the user's. Tell the user, and ask which deployments to look at \
                before reading any logs.
                Why: No release of App-1-checkout-cd goes to the cluster of west.""");
    }
}
