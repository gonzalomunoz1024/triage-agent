package com.triage.agent.watch.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

class SightingsTest {

    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");
    private static final String CHECKOUT = "checkout-7d9f8b6c5-x2x7q";

    private static PodState pod(String name, boolean ready, int restarts, List<String> waiting, List<String> lastExit) {
        return new PodState(name, "Running", ready, restarts, restarts > 0 ? "app" : null, waiting, lastExit);
    }

    private static ClusterEvent event(String reason, String name, int count, Instant at, String message) {
        return new ClusterEvent(at, reason, "Pod", name, count, message);
    }

    // ── pods ─────────────────────────────────────────────────────────────────

    @Test
    void aCrashLoopIsCriticalAndIsOneSignalPerWorkload() {
        List<Sighting> sightings = Sightings.ofPods(List.of(
                pod(CHECKOUT, false, 7, List.of("CrashLoopBackOff"), List.of("Error")),
                pod("checkout-7d9f8b6c5-zzzzz", false, 3, List.of("CrashLoopBackOff"), List.of("Error")),
                pod("pricing-5b8c7d9f4-k8s2p", true, 0, List.of(), List.of())), Map.of(), NOW);

        assertThat(sightings).hasSize(2);
        assertThat(sightings).allSatisfy(one -> {
            assertThat(one.kind()).isEqualTo(Signal.CRASH_LOOP);
            assertThat(one.severity()).isEqualTo(Signal.CRITICAL);
            assertThat(one.key()).isEqualTo("crash_loop|checkout");
            assertThat(one.times()).as("nothing new happened: it was found that way").isZero();
        });
        assertThat(sightings.get(0).title()).isEqualTo("checkout is crash looping (7 restarts)");
        assertThat(sightings.get(0).container()).isEqualTo("app");
        assertThat(sightings.get(0).lines()).singleElement().asString()
                .contains(CHECKOUT, "not ready", "CrashLoopBackOff", "7 restarts of container app", "last exit: Error");
    }

    @Test
    void restartsSinceTheLastLookAreCounted() {
        List<Sighting> sightings = Sightings.ofPods(
                List.of(pod(CHECKOUT, false, 9, List.of("CrashLoopBackOff"), List.of("Error"))),
                Map.of(CHECKOUT, 7), NOW);

        assertThat(sightings).singleElement().satisfies(one -> assertThat(one.times()).isEqualTo(2));
    }

    @Test
    void aCrashLoopOfAContainerKilledForMemorySaysSo() {
        List<Sighting> sightings = Sightings.ofPods(
                List.of(pod(CHECKOUT, false, 4, List.of("CrashLoopBackOff"), List.of("OOMKilled"))), Map.of(), NOW);

        assertThat(sightings).singleElement().satisfies(one -> {
            assertThat(one.kind()).isEqualTo(Signal.OOM_KILLED);
            assertThat(one.severity()).isEqualTo(Signal.CRITICAL);
            assertThat(one.title()).isEqualTo("checkout keeps running out of memory (4 restarts)");
        });
    }

    @Test
    void aMemoryKillIsLoudWhenItHappensWhileWatchingAndQuieterWhenFoundThatWay() {
        PodState killed = pod(CHECKOUT, true, 2, List.of(), List.of("OOMKilled"));

        assertThat(Sightings.ofPods(List.of(killed), Map.of(), NOW)).singleElement().satisfies(one -> {
            assertThat(one.kind()).isEqualTo(Signal.OOM_KILLED);
            assertThat(one.severity()).isEqualTo(Signal.WARNING);
            assertThat(one.times()).isZero();
        });
        assertThat(Sightings.ofPods(List.of(killed), Map.of(CHECKOUT, 1), NOW)).singleElement().satisfies(one -> {
            assertThat(one.severity()).isEqualTo(Signal.CRITICAL);
            assertThat(one.times()).isEqualTo(1);
        });
        assertThat(Sightings.ofPods(List.of(killed), Map.of(CHECKOUT, 2), NOW))
                .as("known, and nothing new happened").isEmpty();
    }

    @Test
    void anImageThatCannotBePulledAndAContainerThatCannotStartAreWarnings() {
        List<Sighting> sightings = Sightings.ofPods(List.of(
                new PodState("web-6c9d8f7b5-q4w8z", "Pending", false, 0, null, List.of("ImagePullBackOff"), List.of()),
                new PodState("api-6c9d8f7b5-q4w8z", "Pending", false, 0, null, List.of("CreateContainerConfigError"),
                        List.of())),
                Map.of(), NOW);

        assertThat(sightings).extracting(Sighting::kind).containsExactly(Signal.IMAGE_PULL, Signal.CONFIG_ERROR);
        assertThat(sightings).extracting(Sighting::severity).containsOnly(Signal.WARNING);
        assertThat(sightings.get(0).title()).isEqualTo("web cannot pull its image");
        assertThat(sightings.get(1).title()).isEqualTo("api cannot start a container (CreateContainerConfigError)");
    }

    @Test
    void aRestartIsASignalOnlyWhenItHappensWhileWatching() {
        PodState restarted = pod(CHECKOUT, true, 5, List.of(), List.of("Error"));

        assertThat(Sightings.ofPods(List.of(restarted), Map.of(), NOW)).as("an old restart count is history").isEmpty();
        assertThat(Sightings.ofPods(List.of(restarted), Map.of(CHECKOUT, 5), NOW)).isEmpty();
        assertThat(Sightings.ofPods(List.of(restarted), Map.of(CHECKOUT, 3), NOW)).singleElement().satisfies(one -> {
            assertThat(one.kind()).isEqualTo(Signal.RESTARTS);
            assertThat(one.title()).isEqualTo("checkout restarted 2 times");
            assertThat(one.times()).isEqualTo(2);
        });
    }

    @Test
    void healthyPodsAreNoSighting() {
        assertThat(Sightings.ofPods(List.of(pod("web-0", true, 0, List.of(), List.of()),
                new PodState("job-x2x7q", "Succeeded", true, 0, null, List.of(), List.of("Completed"))), Map.of(), NOW))
                .isEmpty();
    }

    // ── events ───────────────────────────────────────────────────────────────

    @Test
    void aRecentEventIsASignalAndAnOldOneIsHistory() {
        List<ClusterEvent> events = List.of(
                event("FailedScheduling", "web-6c9d8f7b5-q4w8z", 3, NOW.minusSeconds(60), "0/3 nodes are available"),
                event("FailedMount", "db-0", 9, NOW.minusSeconds(3600), "timed out waiting for the volume"),
                event("Evicted", "old-0", 1, null, "no time on it"));

        List<Sighting> sightings = Sightings.ofEvents(events, Map.of(), NOW, Map.of());

        assertThat(sightings).singleElement().satisfies(one -> {
            assertThat(one.kind()).isEqualTo(Signal.EVENT);
            assertThat(one.severity()).isEqualTo(Signal.WARNING);
            assertThat(one.key()).isEqualTo("event|FailedScheduling|web");
            assertThat(one.title()).isEqualTo("FailedScheduling on web: 0/3 nodes are available");
            assertThat(one.times()).isEqualTo(1);
            assertThat(one.pod()).isEqualTo("web-6c9d8f7b5-q4w8z");
            assertThat(one.lines()).singleElement().asString()
                    .isEqualTo("2026-11-28T09:59:00Z FailedScheduling pod/web-6c9d8f7b5-q4w8z (x3): 0/3 nodes are available");
        });
    }

    @Test
    void anEventSeenBeforeCountsOnlyWhatIsNew() {
        ClusterEvent now = event("FailedMount", "db-0", 9, NOW.minusSeconds(5), "timed out");
        Map<String, Sightings.EventSeen> same = Map.of(now.key(), new Sightings.EventSeen(9, NOW.minusSeconds(5)));
        Map<String, Sightings.EventSeen> fewer = Map.of(now.key(), new Sightings.EventSeen(6, NOW.minusSeconds(90)));
        Map<String, Sightings.EventSeen> earlier = Map.of(now.key(), new Sightings.EventSeen(9, NOW.minusSeconds(90)));

        assertThat(Sightings.ofEvents(List.of(now), same, NOW, Map.of())).isEmpty();
        assertThat(Sightings.ofEvents(List.of(now), fewer, NOW, Map.of())).singleElement()
                .satisfies(one -> assertThat(one.times()).isEqualTo(3));
        assertThat(Sightings.ofEvents(List.of(now), earlier, NOW, Map.of())).singleElement()
                .satisfies(one -> assertThat(one.times()).isEqualTo(1));
        assertThat(Sightings.seen(List.of(now))).containsEntry(now.key(), new Sightings.EventSeen(9, NOW.minusSeconds(5)));
    }

    @Test
    void aFailingProbeIsItsOwnKindOfSignal() {
        List<Sighting> sightings = Sightings.ofEvents(
                List.of(event("Unhealthy", "pricing-5b8c7d9f4-k8s2p", 4, NOW.minusSeconds(10),
                        "Readiness probe failed: HTTP probe failed with statuscode: 503")),
                Map.of(), NOW, Map.of());

        assertThat(sightings).singleElement().satisfies(one -> {
            assertThat(one.kind()).isEqualTo(Signal.PROBE_FAILED);
            assertThat(one.key()).isEqualTo("probe_failed|pricing");
            assertThat(one.title()).isEqualTo("pricing: Readiness probe failed: HTTP probe failed with statuscode: 503");
        });
    }

    @Test
    void anEventThatRepeatsWhatThePodSaysBecomesALineOfThatSignal() {
        Sighting crash = Sightings.ofPods(List.of(pod(CHECKOUT, false, 7, List.of("CrashLoopBackOff"), List.of("Error"))),
                Map.of(), NOW).get(0);
        List<ClusterEvent> events = List.of(
                event("BackOff", CHECKOUT, 57, NOW.minusSeconds(20), "Back-off restarting failed container"),
                event("Unhealthy", CHECKOUT, 12, NOW.minusSeconds(30), "Readiness probe failed: connection refused"),
                event("FailedMount", CHECKOUT, 1, NOW.minusSeconds(30), "secret not found"));

        List<Sighting> sightings = Sightings.ofEvents(events, Map.of(), NOW, Map.of("checkout", crash));

        assertThat(sightings).hasSize(3);
        assertThat(sightings.subList(0, 2)).allSatisfy(one -> {
            assertThat(one.evidence()).isTrue();
            assertThat(one.key()).isEqualTo("crash_loop|checkout");
            assertThat(one.times()).isZero();
        });
        assertThat(sightings.get(0).lines()).containsExactly(
                "BackOff pod/" + CHECKOUT + ": Back-off restarting failed container");
        assertThat(sightings.get(2).evidence()).as("something else about the same pod is its own signal").isFalse();
        assertThat(sightings.get(2).key()).isEqualTo("event|FailedMount|checkout");
    }

    // ── logs ─────────────────────────────────────────────────────────────────

    private static List<LogLine> log(String pod, Instant from, String... texts) {
        List<LogLine> lines = new ArrayList<>();
        for (int i = 0; i < texts.length; i++) {
            lines.add(new LogLine(0, from.plusSeconds(i), pod, "app", texts[i], false));
        }
        return lines;
    }

    @Test
    void anErrorLineIsQuietAndOneWithAStackTraceIsAWarning() {
        Sightings.Read read = Sightings.ofLogs(log(CHECKOUT, NOW.minusSeconds(30),
                "INFO started",
                "ERROR order 4711 failed",
                "ERROR could not price the cart",
                "java.net.ConnectException: Connection refused",
                "\tat com.example.Pricing.call(Pricing.java:42)",
                "INFO done"), List.of(), NOW, null);

        assertThat(read.sightings()).hasSize(2);
        Sighting line = read.sightings().get(0);
        assertThat(line.kind()).isEqualTo(Signal.ERROR);
        assertThat(line.severity()).isEqualTo(Signal.INFO);
        assertThat(line.key()).isEqualTo("error|checkout|error order # failed");
        assertThat(line.workload()).isEqualTo("checkout");
        assertThat(line.pod()).isEqualTo(CHECKOUT);
        assertThat(line.container()).isEqualTo("app");
        assertThat(line.at()).isEqualTo(NOW.minusSeconds(29));
        assertThat(line.times()).isEqualTo(1);
        Sighting trace = read.sightings().get(1);
        assertThat(trace.severity()).isEqualTo(Signal.WARNING);
        assertThat(trace.lines()).hasSize(3);

        assertThat(read.lines()).extracting(LogLine::error).containsExactly(false, true, true, true, true, false);
        assertThat(read.lines()).extracting(LogLine::text).startsWith("INFO started").endsWith("INFO done");
    }

    @Test
    void whatWasWrittenBeforeTheWatchLookedIsShownAndIsNotASignal() {
        Sightings.Read read = Sightings.ofLogs(log(CHECKOUT, NOW.minusSeconds(7200), "ERROR an hour ago"),
                List.of(), NOW, NOW.minus(Sightings.RECENT));

        assertThat(read.sightings()).isEmpty();
        assertThat(read.lines()).singleElement().satisfies(one -> assertThat(one.error()).isTrue());
    }

    @Test
    void aPatternOfThePersonsOwnIsAWarning() {
        Sightings.Read read = Sightings.ofLogs(log(CHECKOUT, NOW, "INFO circuit breaker OPEN for pricing"),
                List.of(Pattern.compile("circuit breaker OPEN")), NOW, null);

        assertThat(read.sightings()).singleElement().satisfies(one -> {
            assertThat(one.kind()).isEqualTo(Signal.PATTERN);
            assertThat(one.severity()).isEqualTo(Signal.WARNING);
            assertThat(one.key()).startsWith("pattern|checkout|circuit breaker OPEN|");
        });
        assertThat(read.lines()).singleElement().satisfies(one -> assertThat(one.error()).isFalse());
    }

    @Test
    void containersOfOnePodAreReadApart() {
        List<LogLine> mixed = List.of(
                new LogLine(0, NOW, CHECKOUT, "app", "ERROR could not price the cart", false),
                new LogLine(0, NOW, CHECKOUT, "sidecar", "INFO proxy ready", false),
                new LogLine(0, NOW, CHECKOUT, "app", "\tat com.example.Pricing.call(Pricing.java:42)", false));

        Sightings.Read read = Sightings.ofLogs(mixed, List.of(), NOW, null);

        assertThat(read.sightings()).singleElement().satisfies(one -> {
            assertThat(one.lines()).hasSize(2);
            assertThat(one.severity()).isEqualTo(Signal.WARNING);
        });
        assertThat(read.lines()).extracting(LogLine::error).containsExactly(true, false, true);
    }

    // ── folding into a signal ────────────────────────────────────────────────

    @Test
    void theSameFaultSeenAgainIsTheSameSignalCountedUp() {
        Sighting first = Sightings.ofLogs(log(CHECKOUT, NOW.minusSeconds(60), "ERROR order 4711 failed"), List.of(), NOW,
                null).sightings().get(0);
        Signal signal = Signal.raised("s_1", "w_1", first);

        assertThat(signal.count()).isEqualTo(1);
        assertThat(signal.state()).isEqualTo(Signal.OPEN);
        assertThat(signal.severity()).isEqualTo(Signal.INFO);
        assertThat(signal.needsAttention()).as("one stray error line").isFalse();
        assertThat(signal.firstSeen()).isEqualTo(NOW.minusSeconds(60));

        for (int i = 1; i < Signal.REPEATED; i++) {
            Sighting again = Sightings.ofLogs(log(CHECKOUT, NOW.plusSeconds(i), "ERROR order " + (4711 + i) + " failed"),
                    List.of(), NOW, null).sightings().get(0);
            signal = signal.seenAgain(again);
        }

        assertThat(signal.count()).isEqualTo(Signal.REPEATED);
        assertThat(signal.severity()).as("it keeps coming back").isEqualTo(Signal.WARNING);
        assertThat(signal.needsAttention()).isTrue();
        assertThat(signal.title()).isEqualTo("ERROR order 4715 failed");
        assertThat(signal.firstSeen()).isEqualTo(NOW.minusSeconds(60));
        assertThat(signal.lastSeen()).isEqualTo(NOW.plusSeconds(4));
    }

    @Test
    void aFaultThatIsStillThereOnlyMovesItsLastSeen() {
        Sighting crash = Sightings.ofPods(List.of(pod(CHECKOUT, false, 7, List.of("CrashLoopBackOff"), List.of("Error"))),
                Map.of(), NOW).get(0);
        Signal signal = Signal.raised("s_1", "w_1", crash)
                .seenAgain(Sighting.evidence(crash.kind(), crash.severity(), crash.key(), crash.title(), "checkout",
                        CHECKOUT, NOW, List.of("before the last restart, app wrote:", "ERROR no pricing url")));

        assertThat(signal.samples()).hasSize(3);
        assertThat(signal.count()).isEqualTo(1);

        Sighting still = Sightings.ofPods(List.of(pod(CHECKOUT, false, 7, List.of("CrashLoopBackOff"), List.of("Error"))),
                Map.of(CHECKOUT, 7), NOW.plusSeconds(30)).get(0);
        Signal later = signal.seenAgain(still);

        assertThat(later.lastSeen()).isEqualTo(NOW.plusSeconds(30));
        assertThat(later.count()).isEqualTo(1);
        assertThat(later.samples()).as("the lines that came with it stay").isEqualTo(signal.samples());

        Signal sameEvidence = later.seenAgain(Sighting.evidence(crash.kind(), crash.severity(), crash.key(),
                crash.title(), "checkout", CHECKOUT, NOW, List.of("ERROR no pricing url")));
        assertThat(sameEvidence.samples()).as("a line it already has is not added twice").hasSize(3);
    }

    @Test
    void aDismissedSignalStaysDismissedWhileTheFaultGoesOn() {
        Sighting crash = Sightings.ofPods(List.of(pod(CHECKOUT, false, 7, List.of("CrashLoopBackOff"), List.of("Error"))),
                Map.of(), NOW).get(0);
        Signal dismissed = Signal.raised("s_1", "w_1", crash).withState(Signal.DISMISSED, null);

        Sighting more = Sightings.ofPods(List.of(pod(CHECKOUT, false, 9, List.of("CrashLoopBackOff"), List.of("Error"))),
                Map.of(CHECKOUT, 7), NOW.plusSeconds(60)).get(0);
        Signal later = dismissed.seenAgain(more);

        assertThat(later.state()).isEqualTo(Signal.DISMISSED);
        assertThat(later.count()).isEqualTo(3);
        assertThat(later.title()).isEqualTo("checkout is crash looping (9 restarts)");
        assertThat(later.needsAttention()).isFalse();
    }

    @Test
    void thePromptOfASignalSaysWhereToLookAndCarriesNoFence() {
        Sighting crash = Sightings.ofPods(List.of(pod(CHECKOUT, false, 7, List.of("CrashLoopBackOff"), List.of("Error"))),
                Map.of(), NOW).get(0);
        Signal signal = Signal.raised("s_1", "w_1", crash).seenAgain(Sighting.evidence(crash.kind(), crash.severity(),
                crash.key(), crash.title(), "checkout", CHECKOUT, NOW, List.of("``` not a fence")));
        Watch watch = Watch.create("w_1", "east", "api.east.example", "payments", null, List.of(), NOW);

        String prompt = SignalBrief.prompt(signal, watch);

        assertThat(prompt).startsWith("Triage: checkout is crash looping (7 restarts)\n");
        assertThat(prompt).contains("namespace payments of the cluster api.east.example", "- Kind: Crash loop",
                "- Workload: checkout", "- Pod: " + CHECKOUT + " (container app)", "-n payments --context east",
                "''' not a fence", "name the file and the line");
        assertThat(prompt).contains("- First seen 2026-11-28T10:00:00Z, last seen 2026-11-28T10:00:00Z (UTC), seen 1 time\n");
        assertThat(prompt.split("```", -1)).as("one fence, opened and closed").hasSize(3);
        assertThat(SignalBrief.label("something new")).isEqualTo("Signal");
    }
}
