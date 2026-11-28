package com.triage.agent.cluster.adapters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.triage.agent.cluster.adapters.inbound.ClusterSelectionAdapter;
import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.LoginResult;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;

import reactor.core.publisher.Mono;

class ClusterSelectionAdapterTest {

    private boolean checked;

    private final ClusterSelectionAdapter adapter = new ClusterSelectionAdapter(new ClusterInboundPort() {
        @Override
        public Mono<ClusterStatus> status(boolean checkLogins) {
            checked |= checkLogins;
            return Mono.just(new ClusterStatus(true, "/usr/local/bin/oc", "4.18.0", "east-checkout", List.of(
                    new ClusterContext("east-checkout", "https://api.east.example:6443", "checkout", true, "unknown", null),
                    new ClusterContext("east-payments", "https://api.east.example:6443", "payments", false, "unknown", null),
                    new ClusterContext("west", "https://api.west.example:6443", null, false, "unknown", null),
                    new ClusterContext("lab", null, "sandbox", false, "unknown", null)), null));
        }

        @Override
        public Mono<OcOutcome> runReadOnly(List<String> args) {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public Mono<LoginResult> login(String input) {
            return Mono.error(new UnsupportedOperationException());
        }
    });

    @Test
    void namesThePickedClustersByContextWithTheProjectsUsedThere() {
        String text = adapter.describe(List.of("east-payments", "west", "lab")).block();

        assertThat(adapter.kind()).isEqualTo("clusters");
        assertThat(text).startsWith("The user picked these clusters for this session.").containsSubsequence(
                "- --context east-payments (projects the user has used there: payments, checkout)\n",
                "- --context west\n",
                "- --context lab (projects the user has used there: sandbox)\n");
        // the API URLs stay out, and nobody is kept waiting for a login check
        assertThat(text).doesNotContain("api.east.example").doesNotContain("6443");
        assertThat(checked).isFalse();
    }

    @Test
    void refusesALoginThatIsNoLongerThere() {
        assertThatThrownBy(() -> adapter.describe(List.of("south")).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("There is no cluster login named south any more.");
    }
}
