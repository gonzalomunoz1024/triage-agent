package com.triage.agent.watch.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** What the app reads out of {@code oc}'s tables and logs, and what it accepts as a watch. */
class ReadingsTest {

    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    // ── pods ─────────────────────────────────────────────────────────────────

    @Test
    void readsThePodTable() {
        List<PodState> pods = PodState.parse("""
                $ oc get pods -n demo --no-headers -o custom-columns=...
                checkout-7d9f8b6c5-x2x7q   Running   checkout          false        7     CrashLoopBackOff   Error      <none>   <none>
                pricing-5b8c7d9f4-k8s2p    Running   pricing,sidecar   true,true    0,2   <none>             <none>     init     0
                batch-28812345-abcde       Succeeded job               false        0     <none>             <none>     <none>   <none>
                web-6c9d8f7b5-q4w8z        Pending   <none>            <none>       <none> <none>            <none>     <none>   <none>
                mem-5b8c7d9f4-zzzzz        Running   mem               true         3     <none>             OOMKilled  <none>   <none>
                [output cut: showing the first 10 of 20 characters. Narrow the command to see the rest.]
                """);

        assertThat(pods).extracting(PodState::name).containsExactly("checkout-7d9f8b6c5-x2x7q",
                "pricing-5b8c7d9f4-k8s2p", "batch-28812345-abcde", "web-6c9d8f7b5-q4w8z", "mem-5b8c7d9f4-zzzzz");
        PodState checkout = pods.get(0);
        assertThat(checkout.ready()).isFalse();
        assertThat(checkout.restarts()).isEqualTo(7);
        assertThat(checkout.restarting()).isEqualTo("checkout");
        assertThat(checkout.waitingFor("CrashLoopBackOff")).isTrue();
        assertThat(checkout.lastExit()).containsExactly("Error");
        assertThat(checkout.unhealthy()).isTrue();
        assertThat(checkout.workload()).isEqualTo("checkout");

        PodState pricing = pods.get(1);
        assertThat(pricing.ready()).isTrue();
        assertThat(pricing.restarts()).isEqualTo(2);
        assertThat(pricing.restarting()).isEqualTo("sidecar");
        assertThat(pricing.unhealthy()).isFalse();

        assertThat(pods.get(2).unhealthy()).as("a job that ran to its end").isFalse();
        assertThat(pods.get(3).unhealthy()).as("a pod with no containers yet").isTrue();
        assertThat(pods.get(4).lastExit()).containsExactly("OOMKilled");
    }

    @Test
    void aTableWithNoPodsIsNoPods() {
        assertThat(PodState.parse("$ oc get pods\nNo resources found in demo namespace.")).isEmpty();
        assertThat(PodState.parse(null)).isEmpty();
        assertThat(PodState.parse("")).isEmpty();
    }

    // ── events ───────────────────────────────────────────────────────────────

    @Test
    void readsTheEventTable() {
        List<ClusterEvent> events = ClusterEvent.parse("""
                $ oc get events -n demo
                2026-11-28T09:58:00Z   <none>                        BackOff            Pod          checkout-7d9f8b6c5-x2x7q   57       Back-off restarting failed container checkout in pod checkout-7d9f8b6c5-x2x7q
                <none>                 2026-11-28T09:59:30.123456Z   FailedScheduling   Pod          web-6c9d8f7b5-q4w8z        <none>   0/3 nodes are available: 3 Insufficient memory.
                2026-11-28T09:57:00Z   <none>                        FailedCreate       ReplicaSet   web-6c9d8f7b5              3        Error creating: pods "web-6c9d8f7b5-" is forbidden: exceeded quota
                No resources found in demo namespace.
                """);

        assertThat(events).hasSize(3);
        ClusterEvent backOff = events.get(0);
        assertThat(backOff.at()).isEqualTo(Instant.parse("2026-11-28T09:58:00Z"));
        assertThat(backOff.reason()).isEqualTo("BackOff");
        assertThat(backOff.count()).isEqualTo(57);
        assertThat(backOff.aboutPod()).isTrue();
        assertThat(backOff.workload()).isEqualTo("checkout");
        assertThat(backOff.message()).startsWith("Back-off restarting failed container");
        assertThat(backOff.key()).isEqualTo("BackOff|Pod/checkout-7d9f8b6c5-x2x7q");

        ClusterEvent scheduling = events.get(1);
        assertThat(scheduling.at()).isEqualTo(Instant.parse("2026-11-28T09:59:30.123456Z"));
        assertThat(scheduling.count()).isEqualTo(1);

        assertThat(events.get(2).workload()).as("an event about something that is not a pod").isEqualTo("web-6c9d8f7b5");
    }

    // ── log lines ────────────────────────────────────────────────────────────

    @Test
    void readsPrefixedAndTimedLogLines() {
        List<LogLine> lines = LogLine.parse("""
                $ oc logs checkout-7d9f8b6c5-x2x7q --all-containers --prefix --timestamps --tail=200
                [pod/checkout-7d9f8b6c5-x2x7q/checkout] 2026-11-28T09:59:58.123456789Z INFO  Starting checkout 1.4.2
                [pod/checkout-7d9f8b6c5-x2x7q/sidecar] 2026-11-28T09:59:59Z ready
                [pod/checkout-7d9f8b6c5-x2x7q/checkout] 2026-11-28T10:00:00Z
                [pod/checkout-7d9f8b6c5-x2x7q/checkout] 2026-11-28T10:00:01+01:00 	at com.example.Pricing.call(Pricing.java:42)
                error: a container name must be specified
                [exit code 1]
                """, "checkout-7d9f8b6c5-x2x7q");

        assertThat(lines).hasSize(3);
        assertThat(lines.get(0).pod()).isEqualTo("checkout-7d9f8b6c5-x2x7q");
        assertThat(lines.get(0).container()).isEqualTo("checkout");
        assertThat(lines.get(0).at()).isEqualTo(Instant.parse("2026-11-28T09:59:58.123456789Z"));
        assertThat(lines.get(0).text()).isEqualTo("INFO  Starting checkout 1.4.2");
        assertThat(lines.get(1).container()).isEqualTo("sidecar");
        assertThat(lines.get(2).text()).as("the indent of a stack frame is kept").startsWith("\tat com.example");
        assertThat(lines.get(2).at()).isEqualTo(Instant.parse("2026-11-28T09:00:01Z"));
    }

    @Test
    void aLineWithNoPrefixBelongsToThePodThatWasAskedFor() {
        List<LogLine> lines = LogLine.parse("2026-11-28T10:00:00Z ERROR boom\nplain line", "web-0");

        assertThat(lines).extracting(LogLine::pod).containsExactly("web-0", "web-0");
        assertThat(lines.get(0).container()).isNull();
        assertThat(lines.get(1).at()).isNull();
    }

    @Test
    void theSameLineReadTwiceHasTheSameIdentityAndAnotherLineHasAnother() {
        LogLine one = new LogLine(0, NOW, "web-0", "web", "ERROR boom", false);
        LogLine same = new LogLine(7, NOW, "web-0", "web", "ERROR boom", true);
        LogLine later = new LogLine(0, NOW.plusSeconds(1), "web-0", "web", "ERROR boom", false);
        LogLine elsewhere = new LogLine(0, NOW, "web-1", "web", "ERROR boom", false);

        assertThat(one.identity()).isEqualTo(same.identity());
        assertThat(one.identity()).isNotEqualTo(later.identity()).isNotEqualTo(elsewhere.identity());
    }

    @Test
    void aVeryLongLineIsCut() {
        List<LogLine> lines = LogLine.parse("[pod/web-0/web] 2026-11-28T10:00:00Z " + "x".repeat(5000), "web-0");

        assertThat(lines.get(0).text().length()).isEqualTo(LogLine.MAX_TEXT_CHARS + 1);
    }

    // ── workloads ────────────────────────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({
            "checkout-7d9f8b6c5-x2x7q, checkout",
            "pricing-service-5b8c7d9f4-k8s2p, pricing-service",
            "checkout-12-x2x7q, checkout",
            "node-exporter-x2x7q, node-exporter",
            "kafka-0, kafka",
            "batch-28812345-zbcdf, batch",
            "standalone, standalone",
            "my-app, my-app",
    })
    void tellsTheWorkloadFromThePodName(String pod, String workload) {
        assertThat(Workloads.of(pod)).isEqualTo(workload);
    }

    // ── a watch ──────────────────────────────────────────────────────────────

    @Test
    void aWatchIsMadeFromWhatThePersonTyped() {
        Watch watch = Watch.create("w_1", "  east  ", "api.east.example", " payments ", " app=checkout ",
                List.of(" timeout ", "", "timeout", "circuit breaker (OPEN|HALF)"), NOW);

        assertThat(watch.context()).isEqualTo("east");
        assertThat(watch.namespace()).isEqualTo("payments");
        assertThat(watch.selector()).isEqualTo("app=checkout");
        assertThat(watch.patterns()).containsExactly("timeout", "circuit breaker (OPEN|HALF)");
        assertThat(watch.paused()).isFalse();
        assertThat(watch.where()).isEqualTo("payments (app=checkout) on api.east.example");
        assertThat(Watch.create("w_2", "east", null, "payments", null, null, NOW).where()).isEqualTo("payments on east");
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
            "'';payments;'';Choose the cluster",
            "--kubeconfig=/tmp/x;payments;'';not the name of a cluster login",
            "east;'';'';Name the namespace",
            "east;Payments;'';not a namespace name",
            "east;pay ments;'';not a namespace name",
            "east;-n;'';not a namespace name",
            "east;payments;--all-namespaces;not a label selector",
            "east;payments;app=x|rm;not a label selector",
            "east;payments;$(id);not a label selector",
    })
    void refusesWhatCannotBeWatched(String context, String namespace, String selector, String why) {
        assertThatThrownBy(() -> Watch.create("w_1", context, null, namespace, selector, List.of(), NOW))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(why);
    }

    @Test
    void refusesAPatternThatIsNotOne() {
        assertThatThrownBy(() -> Watch.create("w_1", "east", null, "payments", null, List.of("(unclosed"), NOW))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not a regular expression");
        assertThatThrownBy(() -> Watch.create("w_1", "east", null, "payments", null,
                List.of("a", "b", "c", "d", "e", "f", "g", "h", "i"), NOW))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at most 8");
    }
}
