package com.triage.agent.watch.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import org.junit.jupiter.api.Test;

import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.LoginResult;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.domain.OcPolicy;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.watch.domain.LogLine;
import com.triage.agent.watch.domain.LogPage;
import com.triage.agent.watch.domain.Signal;
import com.triage.agent.watch.domain.SignalDetail;
import com.triage.agent.watch.domain.WatchBoard;
import com.triage.agent.watch.domain.WatchRequest;
import com.triage.agent.watch.domain.WatchView;
import com.triage.agent.watch.ports.outbound.WatchStorePort;

import reactor.core.publisher.Mono;

class WatchUseCaseTest {

    private static final Instant START = Instant.parse("2026-11-28T10:00:00Z");
    private static final String CHECKOUT = "checkout-7d9f8b6c5-x2x7q";
    private static final String PRICING = "pricing-5b8c7d9f4-k8s2p";

    /** A clock the test moves by hand. */
    private static final class Hands extends Clock {
        Instant now = START;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** A cluster that answers from what the test put in it, and refuses what the read-only policy refuses. */
    private static final class Cluster implements ClusterInboundPort {
        final List<List<String>> ran = new ArrayList<>();
        String pods = "";
        String events = "";
        OcOutcome podsAnswer;
        final Map<String, String> logs = new HashMap<>();
        final Map<String, String> previous = new HashMap<>();

        @Override
        public Mono<ClusterStatus> status(boolean checkLogins) {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public Mono<OcOutcome> runReadOnly(List<String> args) {
            return Mono.error(new AssertionError("a watch runs its commands quietly"));
        }

        @Override
        public Mono<OcOutcome> runQuietly(List<String> args, int maxOutputChars) {
            ran.add(args);
            String line = "oc " + String.join(" ", args);
            if (OcPolicy.check(args) instanceof OcPolicy.Denied denied) {
                return Mono.just(new OcOutcome(OcOutcome.Kind.BLOCKED, line, "BLOCKED: " + denied.reason()
                        + "\nNothing was run."));
            }
            if (args.get(0).equals("get") && args.get(1).equals("pods")) {
                return Mono.just(podsAnswer != null ? podsAnswer : ok(line, pods));
            }
            if (args.get(0).equals("get") && args.get(1).equals("events")) {
                return Mono.just(ok(line, events));
            }
            if (args.get(0).equals("logs")) {
                String text = (args.contains("--previous") ? previous : logs).get(args.get(1));
                return Mono.just(text != null ? ok(line, text) : new OcOutcome(OcOutcome.Kind.FAILED, line,
                        "$ " + line + "\nerror: container is waiting to start\n[exit code 1]"));
            }
            return Mono.error(new AssertionError("unexpected command: " + line));
        }

        @Override
        public Mono<LoginResult> login(String input) {
            return Mono.error(new UnsupportedOperationException());
        }

        static OcOutcome ok(String line, String body) {
            return new OcOutcome(OcOutcome.Kind.OK, line, "$ " + line + "\n" + (body.isEmpty() ? "(no output)" : body));
        }

        List<List<String>> ranWith(String... words) {
            return ran.stream().filter(args -> args.containsAll(List.of(words))).toList();
        }
    }

    private static final class Shelf implements WatchStorePort {
        Kept kept = Kept.NOTHING;
        int saves;

        @Override
        public Kept load() {
            return kept;
        }

        @Override
        public void save(Kept toKeep) {
            kept = toKeep;
            saves++;
        }
    }

    private final Hands clock = new Hands();
    private final Cluster cluster = new Cluster();
    private final Shelf shelf = new Shelf();
    private WatchUseCase watches = useCase(true, 10);

    private WatchUseCase useCase(boolean enabled, int podsPerLook) {
        return new WatchUseCase(cluster, shelf, clock, enabled, 30, 200, podsPerLook, 500);
    }

    private static String row(String name, String phase, boolean ready, int restarts, String waiting, String lastExit) {
        return String.join("   ", name, phase, "app", String.valueOf(ready), String.valueOf(restarts), waiting, lastExit,
                "<none>", "<none>");
    }

    private static String logLine(String pod, Instant at, String text) {
        return "[pod/" + pod + "/app] " + at + " " + text;
    }

    /** checkout is crash looping and says why; pricing is fine. */
    private void aNamespaceInTrouble() {
        cluster.pods = row(CHECKOUT, "Running", false, 7, "CrashLoopBackOff", "Error") + "\n"
                + row(PRICING, "Running", true, 0, "<none>", "<none>");
        cluster.events = START.minusSeconds(20) + "   <none>   BackOff   Pod   " + CHECKOUT
                + "   57   Back-off restarting failed container app\n"
                + START.minusSeconds(40) + "   <none>   FailedScheduling   Pod   web-6c9d8f7b5-q4w8z   2   0/3 nodes are available";
        cluster.logs.put(CHECKOUT, String.join("\n",
                logLine(CHECKOUT, START.minusSeconds(12), "INFO  Starting checkout 1.4.2"),
                logLine(CHECKOUT, START.minusSeconds(11), "ERROR could not price the cart"),
                logLine(CHECKOUT, START.minusSeconds(11), "java.net.ConnectException: Connection refused: pricing-service:8080"),
                logLine(CHECKOUT, START.minusSeconds(11), "\tat com.example.Pricing.call(Pricing.java:42)"),
                logLine(CHECKOUT, START.minusSeconds(10), "INFO  shutting down")));
        cluster.previous.put(CHECKOUT, logLine(CHECKOUT, START.minusSeconds(70), "ERROR Readiness check failed, shutting down"));
        cluster.logs.put(PRICING, logLine(PRICING, START.minusSeconds(5), "INFO  priced 12 carts"));
    }

    private WatchView add(String namespace, String selector, String... patterns) {
        return watches.add(new WatchRequest("east", "api.east.example", namespace, selector, List.of(patterns))).block();
    }

    private WatchBoard board() {
        return watches.board().block();
    }

    private Signal signalOf(String kind) {
        return board().signals().stream().filter(signal -> signal.kind().equals(kind)).findFirst().orElseThrow();
    }

    // ── the first look ───────────────────────────────────────────────────────

    @Test
    void addingAWatchLooksOnceAndRaisesWhatIsWrong() {
        aNamespaceInTrouble();

        WatchView view = add("payments", null);

        assertThat(view.state()).isEqualTo(WatchView.OK);
        assertThat(view.problem()).isNull();
        assertThat(view.checkedAt()).isEqualTo(START);
        assertThat(view.pods()).isEqualTo(2);
        assertThat(view.unhealthy()).isEqualTo(1);
        assertThat(view.open()).isEqualTo(3);
        assertThat(view.cluster()).isEqualTo("api.east.example");

        WatchBoard board = board();
        assertThat(board.enabled()).isTrue();
        assertThat(board.pollSeconds()).isEqualTo(30);
        assertThat(board.watches()).containsExactly(view);
        assertThat(board.signals()).extracting(Signal::kind).as("the loudest first, then the latest")
                .containsExactly(Signal.CRASH_LOOP, Signal.ERROR, Signal.EVENT);
        assertThat(board.attention()).isEqualTo(3);

        Signal crash = board.signals().get(0);
        assertThat(crash.severity()).isEqualTo(Signal.CRITICAL);
        assertThat(crash.title()).isEqualTo("checkout is crash looping (7 restarts)");
        assertThat(crash.workload()).isEqualTo("checkout");
        assertThat(crash.pod()).isEqualTo(CHECKOUT);
        assertThat(crash.container()).isEqualTo("app");
        assertThat(crash.count()).isEqualTo(1);
        assertThat(crash.state()).isEqualTo(Signal.OPEN);
        assertThat(crash.samples()).as("the pod, the event that repeats it, and the log before the restart")
                .containsExactly(
                        "pod " + CHECKOUT + ": Running, not ready, waiting: CrashLoopBackOff, 7 restarts of container app, last exit: Error",
                        "BackOff pod/" + CHECKOUT + ": Back-off restarting failed container app",
                        "before the last restart, app wrote:",
                        "ERROR Readiness check failed, shutting down");

        Signal error = board.signals().get(1);
        assertThat(error.title()).isEqualTo("ERROR could not price the cart");
        assertThat(error.severity()).as("it came with a stack trace").isEqualTo(Signal.WARNING);
        assertThat(error.samples()).hasSize(3);
        assertThat(error.firstSeen()).isEqualTo(START.minusSeconds(11));

        assertThat(board.signals().get(2).title()).isEqualTo("FailedScheduling on web: 0/3 nodes are available");
        assertThat(shelf.kept.watches()).hasSize(1);
        assertThat(shelf.kept.signals()).hasSize(3);
    }

    @Test
    void everyCommandIsReadOnlyAndNamesTheNamespaceAndTheLogin() {
        aNamespaceInTrouble();

        add("payments", null);

        assertThat(cluster.ran).hasSize(5);
        assertThat(cluster.ran).allSatisfy(args -> {
            assertThat(OcPolicy.check(args)).isInstanceOf(OcPolicy.Allowed.class);
            assertThat(args).containsSequence("-n", "payments").containsSequence("--context", "east");
            assertThat(args).doesNotContain("-f", "--follow", "-w", "--watch");
        });
        assertThat(cluster.ran.get(0)).startsWith("get", "pods").contains("--no-headers");
        assertThat(cluster.ran.get(1)).startsWith("get", "events").containsSequence("--field-selector", "type=Warning");
        assertThat(cluster.ranWith("logs", CHECKOUT, "--all-containers")).singleElement()
                .satisfies(args -> assertThat(args).contains("--prefix", "--timestamps", "--tail=200"));
        assertThat(cluster.ranWith("logs", CHECKOUT, "--previous")).singleElement()
                .satisfies(args -> assertThat(args).containsSequence("-c", "app"));
    }

    @Test
    void whatWasLoggedLongBeforeTheWatchIsShownAndIsNotASignal() {
        cluster.pods = row(PRICING, "Running", true, 0, "<none>", "<none>");
        cluster.logs.put(PRICING, logLine(PRICING, START.minusSeconds(7200), "ERROR two hours ago") + "\n"
                + logLine(PRICING, START.minusSeconds(60), "INFO  fine since"));

        WatchView view = add("payments", null);

        assertThat(board().signals()).isEmpty();
        LogPage page = watches.logs(view.id(), 0, null).block();
        assertThat(page.lines()).extracting(LogLine::text).containsExactly("ERROR two hours ago", "INFO  fine since");
        assertThat(page.lines().get(0).error()).isTrue();
    }

    // ── the looks after ──────────────────────────────────────────────────────

    @Test
    void lookingAgainCountsOnlyWhatIsNew() {
        aNamespaceInTrouble();
        WatchView view = add("payments", null);
        cluster.ran.clear();

        clock.now = START.plusSeconds(30);
        watches.check(view.id()).block();

        assertThat(signalOf(Signal.ERROR).count()).as("the same lines, read again").isEqualTo(1);
        assertThat(signalOf(Signal.CRASH_LOOP).count()).isEqualTo(1);
        assertThat(signalOf(Signal.CRASH_LOOP).lastSeen()).as("still there").isEqualTo(START.plusSeconds(30));
        assertThat(signalOf(Signal.EVENT).count()).isEqualTo(1);
        assertThat(cluster.ranWith("logs", CHECKOUT, "--all-containers")).singleElement()
                .satisfies(args -> assertThat(args).contains("--since-time=" + START.minusSeconds(10), "--tail=2000"));
        assertThat(cluster.ranWith("--previous")).as("the log before the restart is read once per restart").isEmpty();

        // two more restarts, the same error again with other numbers in it, and the event counted up
        clock.now = START.plusSeconds(60);
        cluster.pods = row(CHECKOUT, "Running", false, 9, "CrashLoopBackOff", "Error") + "\n"
                + row(PRICING, "Running", true, 0, "<none>", "<none>");
        cluster.logs.put(CHECKOUT, String.join("\n",
                logLine(CHECKOUT, START.plusSeconds(50), "ERROR could not price the cart"),
                logLine(CHECKOUT, START.plusSeconds(50), "java.net.ConnectException: Connection refused: pricing-service:8080")));
        cluster.previous.put(CHECKOUT, logLine(CHECKOUT, START.plusSeconds(40), "ERROR no pricing url"));
        cluster.events = cluster.events.replace("   2   0/3 nodes", "   5   0/3 nodes");
        watches.check(view.id()).block();

        Signal crash = signalOf(Signal.CRASH_LOOP);
        assertThat(crash.count()).isEqualTo(3);
        assertThat(crash.title()).isEqualTo("checkout is crash looping (9 restarts)");
        assertThat(crash.samples()).contains("ERROR no pricing url").doesNotContain("ERROR Readiness check failed, shutting down");
        assertThat(signalOf(Signal.ERROR).count()).isEqualTo(2);
        assertThat(signalOf(Signal.EVENT).count()).isEqualTo(4);
        assertThat(board().signals()).hasSize(3);
        assertThat(watches.logs(view.id(), 0, null).block().lines()).hasSize(8);
    }

    @Test
    void aRestartWhileWatchingIsASignalAndBringsTheLogFromBefore() {
        cluster.pods = row(PRICING, "Running", true, 0, "<none>", "<none>");
        cluster.logs.put(PRICING, logLine(PRICING, START.minusSeconds(5), "INFO  priced 12 carts"));
        WatchView view = add("payments", null);
        assertThat(board().signals()).isEmpty();

        clock.now = START.plusSeconds(30);
        cluster.pods = row(PRICING, "Running", true, 1, "<none>", "OOMKilled");
        cluster.previous.put(PRICING, logLine(PRICING, START.plusSeconds(20), "INFO  loading the whole catalogue"));
        watches.check(view.id()).block();

        assertThat(board().signals()).singleElement().satisfies(signal -> {
            assertThat(signal.kind()).isEqualTo(Signal.OOM_KILLED);
            assertThat(signal.severity()).isEqualTo(Signal.CRITICAL);
            assertThat(signal.title()).isEqualTo("pricing was killed for running out of memory (1 restart)");
            assertThat(signal.samples()).contains("before the last restart, app wrote:", "INFO  loading the whole catalogue");
        });
    }

    @Test
    void aPatternOfThePersonsOwnRaisesASignal() {
        cluster.pods = row(PRICING, "Running", true, 0, "<none>", "<none>");
        cluster.logs.put(PRICING, logLine(PRICING, START.minusSeconds(5), "INFO  circuit breaker OPEN for tax-service"));

        add("payments", null, "circuit breaker OPEN");

        assertThat(board().signals()).singleElement().satisfies(signal -> {
            assertThat(signal.kind()).isEqualTo(Signal.PATTERN);
            assertThat(signal.severity()).isEqualTo(Signal.WARNING);
            assertThat(signal.workload()).isEqualTo("pricing");
        });
    }

    @Test
    void aSelectorNarrowsThePodsAndTheEvents() {
        aNamespaceInTrouble();
        cluster.pods = row(CHECKOUT, "Running", false, 7, "CrashLoopBackOff", "Error");

        add("payments", "app=checkout");

        assertThat(cluster.ran.get(0)).containsSequence("-l", "app=checkout");
        assertThat(board().signals()).extracting(Signal::kind).as("the event about web is someone else's")
                .containsExactly(Signal.CRASH_LOOP, Signal.ERROR);
    }

    @Test
    void aPodInWhichNothingRanIsNotAskedForItsLog() {
        cluster.pods = row("web-6c9d8f7b5-q4w8z", "Pending", false, 0, "ImagePullBackOff", "<none>") + "\n"
                + row("new-6c9d8f7b5-aaaaa", "Pending", false, 0, "ContainerCreating", "<none>") + "\n"
                + row("job-28812345-zbcdf", "Succeeded", false, 0, "<none>", "Completed");

        add("payments", null);

        assertThat(cluster.ranWith("logs")).isEmpty();
        assertThat(board().signals()).singleElement().satisfies(signal -> {
            assertThat(signal.kind()).isEqualTo(Signal.IMAGE_PULL);
            assertThat(signal.title()).isEqualTo("web cannot pull its image");
        });
    }

    @Test
    void quietPodsTakeTurnsAndPodsInTroubleComeFirst() {
        watches = useCase(true, 2);
        StringBuilder table = new StringBuilder(row(CHECKOUT, "Running", false, 7, "CrashLoopBackOff", "Error"));
        for (String name : List.of("a-0", "b-0", "c-0")) {
            table.append('\n').append(row(name, "Running", true, 0, "<none>", "<none>"));
            cluster.logs.put(name, logLine(name, START.minusSeconds(5), "INFO  fine"));
        }
        cluster.pods = table.toString();
        cluster.logs.put(CHECKOUT, logLine(CHECKOUT, START.minusSeconds(5), "INFO  starting"));

        WatchView view = add("payments", null);
        watches.check(view.id()).block();
        watches.check(view.id()).block();

        List<String> read = cluster.ranWith("logs", "--all-containers").stream().map(args -> args.get(1)).toList();
        assertThat(read).containsExactly(CHECKOUT, "a-0", CHECKOUT, "b-0", CHECKOUT, "c-0");
    }

    // ── looks that fail ──────────────────────────────────────────────────────

    @Test
    void anExpiredLoginIsSaidAndTheWatchWaitsBeforeItTriesAgain() {
        cluster.podsAnswer = new OcOutcome(OcOutcome.Kind.FAILED, "oc get pods", "$ oc get pods\nerror: You must be "
                + "logged in to the server (Unauthorized)\n[exit code 1]\nThe login for this cluster is missing or has "
                + "expired. Do not retry. Ask the user to run \"oc login\" for this cluster in Terminal.");

        WatchView view = add("payments", null);

        assertThat(view.state()).isEqualTo(WatchView.LOGIN_EXPIRED);
        assertThat(view.problem()).contains("api.east.example", "Sign in again");
        assertThat(board().signals()).isEmpty();
        assertThat(cluster.ran).as("nothing else is asked of a cluster that will not answer").hasSize(1);

        clock.now = START.plusSeconds(30);
        watches.lookAtAll().block();
        assertThat(cluster.ran).as("it is not its turn yet").hasSize(1);

        // signed in again: asking for a look does not wait for the turn
        aNamespaceInTrouble();
        cluster.podsAnswer = null;
        WatchView after = watches.check(view.id()).block();
        assertThat(after.state()).isEqualTo(WatchView.OK);
        assertThat(after.problem()).isNull();

        clock.now = START.plusSeconds(60);
        int before = cluster.ran.size();
        watches.lookAtAll().block();
        assertThat(cluster.ran.size()).as("and its turns come again").isGreaterThan(before);
    }

    @Test
    void aNamespaceTheLoginMayNotReadIsSaid() {
        cluster.podsAnswer = new OcOutcome(OcOutcome.Kind.FAILED, "oc get pods", "$ oc get pods -n payments\nError from "
                + "server (Forbidden): pods is forbidden: User \"developer\" cannot list resource \"pods\" in API group "
                + "\"\" in the namespace \"payments\"\n[exit code 1]");

        WatchView view = add("payments", null);

        assertThat(view.state()).isEqualTo(WatchView.FAILING);
        assertThat(view.problem()).startsWith("Your login may not read the pods of payments on api.east.example")
                .contains("cannot list resource");
    }

    @Test
    void aClusterThatDoesNotAnswerIsSaid() {
        cluster.podsAnswer = new OcOutcome(OcOutcome.Kind.FAILED, "oc get pods", "$ oc get pods\n(no output)\n"
                + "[stopped: no result after 30 seconds]");

        assertThat(add("payments", null).problem()).isEqualTo("The cluster api.east.example did not answer in time.");

        cluster.podsAnswer = new OcOutcome(OcOutcome.Kind.FAILED, "oc get pods", "$ oc get pods\nUnable to connect to "
                + "the server: dial tcp: lookup api.east.example: no such host\n[exit code 1]");
        assertThat(add("orders", null).problem()).startsWith("Unable to connect to the server");
    }

    // ── the person's own doing ───────────────────────────────────────────────

    @Test
    void aPausedWatchIsNotLookedAtAndTakingItUpAgainLooksAtOnce() {
        aNamespaceInTrouble();
        WatchView view = add("payments", null);
        cluster.ran.clear();

        WatchView paused = watches.pause(view.id(), true).block();
        assertThat(paused.state()).isEqualTo(WatchView.PAUSED);
        assertThat(paused.paused()).isTrue();
        clock.now = START.plusSeconds(300);
        watches.lookAtAll().block();
        assertThat(cluster.ran).isEmpty();
        assertThat(shelf.kept.watches().get(0).paused()).isTrue();

        WatchView again = watches.pause(view.id(), false).block();
        assertThat(again.state()).isEqualTo(WatchView.OK);
        assertThat(again.checkedAt()).isEqualTo(START.plusSeconds(300));
        assertThat(cluster.ran).isNotEmpty();
    }

    @Test
    void theSameNamespaceIsNotWatchedTwiceAndThereIsAMostOfWatches() {
        add("payments", null);

        assertThatThrownBy(() -> add("payments", null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("payments on api.east.example is already watched.");
        assertThat(add("payments", "app=checkout").selector()).as("another part of it is another watch")
                .isEqualTo("app=checkout");
        assertThatThrownBy(() -> watches.add(null).block()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> add("Not A Namespace", null)).isInstanceOf(IllegalArgumentException.class);

        for (int i = 2; i < WatchUseCase.MAX_WATCHES; i++) {
            add("team-" + i, null);
        }
        assertThatThrownBy(() -> add("one-too-many", null)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Remove one first");
    }

    @Test
    void aSignalCarriesThePromptOfItsSessionAndRemembersTheSession() {
        aNamespaceInTrouble();
        add("payments", null);
        Signal crash = signalOf(Signal.CRASH_LOOP);

        SignalDetail detail = watches.signal(crash.id()).block();
        assertThat(detail.signal()).isEqualTo(crash);
        assertThat(detail.watch().namespace()).isEqualTo("payments");
        assertThat(detail.prompt()).startsWith("Triage: checkout is crash looping (7 restarts)")
                .contains("-n payments --context east", "ERROR Readiness check failed, shutting down");

        Signal triaged = watches.mark(crash.id(), Signal.TRIAGED, "  run_42  ").block();
        assertThat(triaged.state()).isEqualTo(Signal.TRIAGED);
        assertThat(triaged.session()).isEqualTo("run_42");
        assertThat(board().attention()).isEqualTo(2);
        assertThat(board().signals()).last().as("what is dealt with goes below what is open").isEqualTo(triaged);
        assertThat(shelf.kept.signals()).contains(triaged);

        Signal dismissed = watches.mark(crash.id(), Signal.DISMISSED, "run_42").block();
        assertThat(dismissed.session()).isNull();
        assertThat(watches.mark(crash.id(), Signal.OPEN, null).block().state()).isEqualTo(Signal.OPEN);

        assertThatThrownBy(() -> watches.mark(crash.id(), "closed", null).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("open, triaged, dismissed");
        assertThatThrownBy(() -> watches.mark("s_nothing", Signal.OPEN, null).block())
                .isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> watches.signal("s_nothing").block()).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void aDismissedSignalIsForgottenADayAfterTheFaultStopped() {
        aNamespaceInTrouble();
        WatchView view = add("payments", null);
        watches.mark(signalOf(Signal.EVENT).id(), Signal.DISMISSED, null).block();

        cluster.events = "";
        clock.now = START.plusSeconds(3600);
        watches.check(view.id()).block();
        assertThat(board().signals()).extracting(Signal::kind).contains(Signal.EVENT);

        clock.now = START.plusSeconds(25 * 3600);
        watches.check(view.id()).block();
        assertThat(board().signals()).extracting(Signal::kind).doesNotContain(Signal.EVENT);
    }

    @Test
    void theLogCanBeReadFromWhereThePageStopped() {
        aNamespaceInTrouble();
        WatchView view = add("payments", null);

        LogPage all = watches.logs(view.id(), 0, null).block();
        assertThat(all.lines()).hasSize(6);
        assertThat(all.lines()).extracting(LogLine::seq).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
        assertThat(all.lines()).extracting(LogLine::text).as("in the order they were written, whichever pod wrote them")
                .startsWith("INFO  Starting checkout 1.4.2").endsWith("INFO  priced 12 carts");
        assertThat(all.lines()).extracting(LogLine::error).containsExactly(false, true, true, true, false, false);
        assertThat(all.last()).isEqualTo(6);
        assertThat(all.pods()).containsExactly(CHECKOUT, PRICING);

        assertThat(watches.logs(view.id(), 4, null).block().lines()).extracting(LogLine::seq).containsExactly(5L, 6L);
        assertThat(watches.logs(view.id(), 0, PRICING).block().lines()).singleElement()
                .satisfies(line -> assertThat(line.pod()).isEqualTo(PRICING));
        assertThat(watches.logs(view.id(), 6, null).block().lines()).isEmpty();
        assertThatThrownBy(() -> watches.logs("w_nothing", 0, null).block()).isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void theBufferLetsTheOldestLinesGo() {
        cluster.pods = row(PRICING, "Running", true, 0, "<none>", "<none>");
        StringBuilder log = new StringBuilder();
        for (int i = 0; i < 700; i++) {
            log.append(logLine(PRICING, START.minusSeconds(800 - i), "INFO  line " + i)).append('\n');
        }
        cluster.logs.put(PRICING, log.toString());

        WatchView view = add("payments", null);

        LogPage page = watches.logs(view.id(), 0, null).block();
        assertThat(page.lines()).hasSize(500);
        assertThat(page.lines().get(0).text()).isEqualTo("INFO  line 200");
        assertThat(page.last()).isEqualTo(700);
    }

    @Test
    void removingAWatchForgetsItsSignals() {
        aNamespaceInTrouble();
        WatchView view = add("payments", null);

        watches.remove(view.id()).block();

        assertThat(board().watches()).isEmpty();
        assertThat(board().signals()).isEmpty();
        assertThat(shelf.kept.watches()).isEmpty();
        assertThat(shelf.kept.signals()).isEmpty();
        assertThatThrownBy(() -> watches.remove(view.id()).block()).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> watches.check(view.id()).block()).isInstanceOf(NoSuchElementException.class);
        assertThatThrownBy(() -> watches.pause(view.id(), true).block()).isInstanceOf(NoSuchElementException.class);
    }

    // ── between starts of the app ────────────────────────────────────────────

    @Test
    void watchesAndSignalsAreThereAfterARestartAndTheSameFaultIsTheSameSignal() {
        aNamespaceInTrouble();
        WatchView view = add("payments", null);
        Signal crash = signalOf(Signal.CRASH_LOOP);
        watches.mark(crash.id(), Signal.TRIAGED, "run_42").block();

        watches = useCase(true, 10);

        WatchBoard board = board();
        assertThat(board.watches()).singleElement().satisfies(kept -> {
            assertThat(kept.id()).isEqualTo(view.id());
            assertThat(kept.state()).isEqualTo(WatchView.STARTING);
            assertThat(kept.open()).isEqualTo(2);
        });
        assertThat(board.signals()).hasSize(3);

        clock.now = START.plusSeconds(120);
        watches.lookAtAll().block();

        assertThat(board().signals()).hasSize(3);
        Signal again = signalOf(Signal.CRASH_LOOP);
        assertThat(again.id()).isEqualTo(crash.id());
        assertThat(again.state()).isEqualTo(Signal.TRIAGED);
        assertThat(again.session()).isEqualTo("run_42");
        assertThat(again.count()).isEqualTo(1);
        assertThat(again.lastSeen()).isEqualTo(START.plusSeconds(120));
    }

    @Test
    void whatALookOnTheTimerFindsIsWrittenDownToo() {
        cluster.pods = row(PRICING, "Running", true, 0, "<none>", "<none>");
        cluster.logs.put(PRICING, logLine(PRICING, START.minusSeconds(5), "INFO  priced 12 carts"));
        add("payments", null);
        assertThat(shelf.kept.signals()).isEmpty();
        int saves = shelf.saves;

        clock.now = START.plusSeconds(30);
        watches.lookAtAll().block();
        assertThat(shelf.saves).as("nothing changed, so nothing is written").isEqualTo(saves);

        clock.now = START.plusSeconds(60);
        cluster.pods = row(PRICING, "Running", false, 3, "CrashLoopBackOff", "Error");
        watches.lookAtAll().block();

        assertThat(shelf.kept.signals()).singleElement()
                .satisfies(signal -> assertThat(signal.kind()).isEqualTo(Signal.CRASH_LOOP));
        assertThat(shelf.saves).isEqualTo(saves + 1);
    }

    @Test
    void switchedOffKeepsWatchesAndSaysSo() {
        watches = useCase(false, 10);
        aNamespaceInTrouble();

        add("payments", null);
        watches.start();

        assertThat(board().enabled()).isFalse();
        assertThat(board().watches()).hasSize(1);
    }

    @Test
    void whatCannotBeSavedDoesNotStopAWatch() {
        WatchStorePort broken = new WatchStorePort() {
            @Override
            public Kept load() {
                throw new IllegalStateException("the disk is gone");
            }

            @Override
            public void save(Kept kept) {
                throw new IllegalStateException("the disk is gone");
            }
        };
        watches = new WatchUseCase(cluster, broken, clock, true, 30, 200, 10, 500);
        aNamespaceInTrouble();

        assertThat(add("payments", null).state()).isEqualTo(WatchView.OK);
        assertThat(board().signals()).hasSize(3);
    }
}
