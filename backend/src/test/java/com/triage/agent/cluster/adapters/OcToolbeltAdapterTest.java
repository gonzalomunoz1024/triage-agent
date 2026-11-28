package com.triage.agent.cluster.adapters;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.cluster.adapters.inbound.OcToolbeltAdapter;
import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.LoginResult;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;

import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class OcToolbeltAdapterTest {

    private final List<List<String>> ran = new ArrayList<>();
    private ClusterStatus status = new ClusterStatus(true, "/usr/local/bin/oc", "4.15.12", "east",
            List.of(new ClusterContext("east", "https://api.east.example:6443", "checkout", true, "unknown", null),
                    new ClusterContext("west", "https://api.west.example:6443", null, false, "unknown", null)),
            null);
    private OcOutcome.Kind kind = OcOutcome.Kind.OK;

    private final OcToolbeltAdapter toolbelt = new OcToolbeltAdapter(new ClusterInboundPort() {
        @Override
        public Mono<ClusterStatus> status(boolean checkLogins) {
            return Mono.just(status);
        }

        @Override
        public Mono<OcOutcome> runReadOnly(List<String> args) {
            ran.add(args);
            return Mono.just(new OcOutcome(kind, "oc " + String.join(" ", args), "output"));
        }

        @Override
        public Mono<LoginResult> login(String input) {
            return Mono.error(new UnsupportedOperationException());
        }
    });

    @Test
    void offersOneToolWithAnArgsArray() {
        assertThat(toolbelt.id()).isEqualTo("oc");
        assertThat(toolbelt.maxToolRounds()).isGreaterThan(8);
        assertThat(toolbelt.tools()).singleElement().satisfies(tool -> {
            assertThat(tool.name()).isEqualTo("run_oc");
            assertThat(tool.description()).contains("read-only");
            assertThat(tool.inputSchema().get("required")).isEqualTo(List.of("args"));
        });
    }

    @Test
    void passesTheArgumentsToTheClusterSliceAndReportsTheOutcome() {
        ToolOutput output = toolbelt.call("run_oc", Map.of("args", List.of("get", "pods", "-n", "checkout"))).block();
        assertThat(output).isEqualTo(new ToolOutput("output", ToolOutput.OK));
        assertThat(ran).containsExactly(List.of("get", "pods", "-n", "checkout"));

        kind = OcOutcome.Kind.BLOCKED;
        assertThat(toolbelt.call("run_oc", Map.of("args", List.of("delete", "pod", "x"))).block().outcome())
                .isEqualTo(ToolOutput.BLOCKED);
        kind = OcOutcome.Kind.FAILED;
        assertThat(toolbelt.call("run_oc", Map.of("args", List.of("get", "pods"))).block().outcome())
                .isEqualTo(ToolOutput.FAILED);
    }

    @Test
    void acceptsACommandStringWhenTheModelIgnoresTheSchema() {
        toolbelt.call("run_oc", Map.of("command", "oc get pods -l 'app in (a, b)' -o \"jsonpath={.items[*].metadata.name}\""))
                .block();
        toolbelt.call("run_oc", Map.of("args", "get pods  -n   checkout")).block();
        toolbelt.call("run_oc", Map.of("args", List.of("logs", "x", "--tail", 50))).block();
        toolbelt.call("run_oc", Map.of()).block();

        assertThat(ran).containsExactly(
                List.of("oc", "get", "pods", "-l", "app in (a, b)", "-o", "jsonpath={.items[*].metadata.name}"),
                List.of("get", "pods", "-n", "checkout"),
                List.of("logs", "x", "--tail", "50"),
                List.of());
    }

    @Test
    void refusesAnUnknownTool() {
        StepVerifier.create(toolbelt.call("run_shell", Map.of("args", List.of("ls"))))
                .expectErrorMessage("Unknown tool: run_shell")
                .verify();
        assertThat(ran).isEmpty();
    }

    @Test
    void tellsTheModelWhichClustersItCanUse() {
        String instructions = toolbelt.instructions().block();

        assertThat(instructions).contains("run_oc").contains("read-only").contains("Do not retry")
                .contains("- east (default namespace checkout) [current]").endsWith("- west")
                .doesNotContain("api.east.example");
    }

    @Test
    void tellsTheModelWhenNothingCanRun() {
        status = new ClusterStatus(true, "/usr/local/bin/oc", "4.15.12", null, List.of(), "no logins");
        assertThat(toolbelt.instructions().block()).contains("not logged in to any cluster");

        status = ClusterStatus.missing("not found");
        assertThat(toolbelt.instructions().block()).contains("oc is not installed");
    }
}
