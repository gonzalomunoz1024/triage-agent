package com.triage.agent.watch.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.watch.domain.ClusterEvent;
import com.triage.agent.watch.domain.LogLine;
import com.triage.agent.watch.domain.LogPage;
import com.triage.agent.watch.domain.PodState;
import com.triage.agent.watch.domain.Sighting;
import com.triage.agent.watch.domain.Sightings;
import com.triage.agent.watch.domain.Signal;
import com.triage.agent.watch.domain.SignalBrief;
import com.triage.agent.watch.domain.SignalDetail;
import com.triage.agent.watch.domain.Watch;
import com.triage.agent.watch.domain.WatchBoard;
import com.triage.agent.watch.domain.WatchRequest;
import com.triage.agent.watch.domain.WatchView;
import com.triage.agent.watch.ports.inbound.WatchInboundPort;
import com.triage.agent.watch.ports.outbound.WatchStorePort;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Log monitoring. Every watch is looked at in turn: the state of its pods, its warning events and
 * what its pods logged since the last look. What reads as trouble becomes a {@link Signal}; the same
 * fault seen again is the same signal, counted up.
 *
 * <p>A look is a handful of {@code oc} commands that end, run with the person's own login through the
 * same read-only policy an agent's commands pass. Nothing streams and nothing stays connected: the
 * cluster sees what it would see if the person typed {@code oc get pods} and {@code oc logs} every
 * half minute. Log lines are kept in memory only; signals, with the few lines that show them, are
 * kept on disk.
 */
@Slf4j
@Service
public class WatchUseCase implements WatchInboundPort {

    static final int MAX_WATCHES = 20;
    static final int MAX_SIGNALS = 300;
    /** How much of one table the app reads: several hundred pods fit. */
    static final int TABLE_CHARS = 400_000;
    static final int LOG_CHARS = 300_000;
    /** The most lines one command reads once the watch knows where it stopped reading. */
    static final int CATCH_UP_LINES = 2000;
    /** How much of the log of the container that ran before a restart goes with the signal. */
    static final int PREVIOUS_LINES = 20;
    static final int LOGS_AT_ONCE = 3;
    static final int WATCHES_AT_ONCE = 2;
    static final int PAGE_LINES = 1000;
    /** How many lines back a watch still knows it has read, so that a line read twice is kept once. */
    static final int REMEMBERED_LINES = 20_000;
    static final int MIN_POLL_SECONDS = 10;
    static final Duration LONGEST_WAIT = Duration.ofMinutes(10);
    static final Duration FORGET_DISMISSED_AFTER = Duration.ofHours(24);
    static final Duration FORGET_AFTER = Duration.ofDays(7);
    static final int MAX_PROBLEM_CHARS = 300;
    static final int MAX_SESSION_CHARS = 120;
    private static final String LOGIN_GONE = "The login for this cluster is missing or has expired";
    private static final Set<String> NOT_STARTED = Set.of("ContainerCreating", "PodInitializing", "ImagePullBackOff",
            "ErrImagePull", "InvalidImageName", "CreateContainerConfigError", "CreateContainerError");

    private final ClusterInboundPort clusters;
    private final WatchStorePort store;
    private final Clock clock;
    private final boolean enabled;
    private final Duration poll;
    private final int tailLines;
    private final int podsPerLook;
    private final int bufferLines;

    private final Object lock = new Object();
    private final Map<String, Watching> watching = new LinkedHashMap<>();
    private final Map<String, Signal> signals = new LinkedHashMap<>();
    private boolean unsaved;
    private Disposable timer;

    /** A watch with everything the app remembers between two looks at it. None of it is kept on disk. */
    private static final class Watching {
        Watch watch;
        List<Pattern> patterns;
        String state = WatchView.STARTING;
        String problem;
        Instant checkedAt;
        int pods;
        int unhealthy;
        int failures;
        /** After a look that failed, the next one waits until then. */
        Instant notBefore;
        /** The look that is going on, shared by everyone who asks for one meanwhile. */
        Mono<Void> looking;
        long sequence;
        int rotation;
        final ArrayDeque<LogLine> buffer = new ArrayDeque<>();
        final LinkedHashSet<Long> read = new LinkedHashSet<>();
        /** Per pod: when its newest line was written, which is where the next read starts. */
        final Map<String, Instant> newestLine = new HashMap<>();
        final Map<String, Integer> restarts = new HashMap<>();
        /** Per pod: the restart count whose previous log is already with its signal. */
        final Map<String, Integer> previousRead = new HashMap<>();
        Map<String, Sightings.EventSeen> events = new HashMap<>();

        Watching(Watch watch) {
            this.watch = watch;
            this.patterns = compiled(watch.patterns());
        }
    }

    /** One pod's log, as one look reads it. */
    private record LogRead(PodState pod, Instant since, Sighting primary, boolean previous) {
    }

    private record LogResult(LogRead read, List<LogLine> lines, List<LogLine> before) {
    }

    private record Plan(List<Sighting> podSightings, Map<String, Sighting> primaries, List<LogRead> reads) {
    }

    public WatchUseCase(ClusterInboundPort clusters, WatchStorePort store, Clock clock,
            @Value("${triage.watch.enabled:true}") boolean enabled,
            @Value("${triage.watch.poll-seconds:30}") long pollSeconds,
            @Value("${triage.watch.log-tail-lines:200}") int tailLines,
            @Value("${triage.watch.pods-per-look:10}") int podsPerLook,
            @Value("${triage.watch.buffer-lines:5000}") int bufferLines) {
        this.clusters = clusters;
        this.store = store;
        this.clock = clock;
        this.enabled = enabled;
        this.poll = Duration.ofSeconds(pollSeconds <= 0 ? 0 : Math.max(MIN_POLL_SECONDS, pollSeconds));
        this.tailLines = Math.max(10, Math.min(CATCH_UP_LINES, tailLines));
        this.podsPerLook = Math.max(1, Math.min(50, podsPerLook));
        this.bufferLines = Math.max(200, Math.min(100_000, bufferLines));
        WatchStorePort.Kept kept;
        try {
            kept = store.load();
        } catch (RuntimeException e) {
            log.warn("the watches could not be loaded: {}", e.toString());
            kept = WatchStorePort.Kept.NOTHING;
        }
        for (Watch watch : kept.watches()) {
            if (watch != null && watch.id() != null && watch.context() != null && watch.namespace() != null) {
                watching.put(watch.id(), new Watching(watch));
            }
        }
        for (Signal signal : kept.signals()) {
            if (signal != null && signal.id() != null && watching.containsKey(signal.watchId())
                    && signal.lastSeen() != null && signal.firstSeen() != null) {
                signals.put(signal.id(), signal);
            }
        }
    }

    // ── the timer ────────────────────────────────────────────────────────────

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!enabled || poll.isZero()) {
            log.info("log monitoring is switched off: watches are kept and not looked at");
            return;
        }
        synchronized (lock) {
            if (timer != null) {
                return;
            }
            timer = Flux.interval(Duration.ofSeconds(2), poll)
                    .onBackpressureDrop()
                    .concatMap(tick -> lookAtAll().onErrorResume(error -> {
                        log.warn("a round of looks failed: {}", error.toString());
                        return Mono.empty();
                    }), 1)
                    .subscribe();
        }
    }

    @PreDestroy
    public void stop() {
        synchronized (lock) {
            if (timer != null) {
                timer.dispose();
                timer = null;
            }
        }
    }

    /** Looks at every watch whose turn it is. */
    Mono<Void> lookAtAll() {
        return Mono.defer(() -> {
            Instant now = clock.instant();
            List<String> due = new ArrayList<>();
            synchronized (lock) {
                for (Watching one : watching.values()) {
                    boolean waits = one.notBefore != null && now.isBefore(one.notBefore);
                    if (!one.watch.paused() && one.looking == null && !waits) {
                        due.add(one.watch.id());
                    }
                }
            }
            return Flux.fromIterable(due)
                    .flatMap(id -> look(id).onErrorResume(error -> Mono.empty()), WATCHES_AT_ONCE)
                    .then(saveIfChanged());
        });
    }

    // ── what the page asks for ───────────────────────────────────────────────

    @Override
    public Mono<WatchBoard> board() {
        return Mono.fromSupplier(() -> {
            synchronized (lock) {
                List<WatchView> views = watching.values().stream().map(this::view).toList();
                List<Signal> ordered = signals.values().stream()
                        .sorted(Comparator.comparing((Signal signal) -> !Signal.OPEN.equals(signal.state()))
                                .thenComparing(signal -> -Signal.rank(signal.severity()))
                                .thenComparing(Signal::lastSeen, Comparator.reverseOrder()))
                        .toList();
                int attention = (int) ordered.stream().filter(Signal::needsAttention).count();
                return new WatchBoard(enabled && !poll.isZero(), poll.toSeconds(), views, ordered, attention);
            }
        });
    }

    @Override
    public Mono<WatchView> add(WatchRequest request) {
        return Mono.defer(() -> {
            if (request == null) {
                throw new IllegalArgumentException("Choose the cluster to watch.");
            }
            Watch watch = Watch.create("w_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12),
                    request.context(), request.cluster(), request.namespace(), request.selector(), request.patterns(),
                    clock.instant());
            synchronized (lock) {
                if (watching.size() >= MAX_WATCHES) {
                    throw new IllegalArgumentException("There are " + MAX_WATCHES + " watches already, which is the "
                            + "most the app keeps. Remove one first.");
                }
                for (Watching other : watching.values()) {
                    if (other.watch.context().equals(watch.context()) && other.watch.namespace().equals(watch.namespace())
                            && Objects.equals(other.watch.selector(), watch.selector())) {
                        throw new IllegalArgumentException(watch.where() + " is already watched.");
                    }
                }
                watching.put(watch.id(), new Watching(watch));
                unsaved = true;
            }
            return look(watch.id()).then(saveIfChanged()).then(Mono.fromSupplier(() -> viewOf(watch.id())));
        });
    }

    @Override
    public Mono<Void> remove(String id) {
        return Mono.defer(() -> {
            synchronized (lock) {
                if (watching.remove(id) == null) {
                    throw new NoSuchElementException("There is no watch " + id + ".");
                }
                signals.values().removeIf(signal -> id.equals(signal.watchId()));
                unsaved = true;
            }
            return saveIfChanged();
        });
    }

    @Override
    public Mono<WatchView> pause(String id, boolean paused) {
        return Mono.defer(() -> {
            synchronized (lock) {
                Watching one = known(id);
                one.watch = one.watch.withPaused(paused);
                one.notBefore = null;
                one.failures = 0;
                unsaved = true;
            }
            // taking a watch up again looks straight away, so the page is not left showing what was true before
            Mono<Void> then = paused ? Mono.empty() : look(id);
            return then.then(saveIfChanged()).then(Mono.fromSupplier(() -> viewOf(id)));
        });
    }

    @Override
    public Mono<WatchView> check(String id) {
        return look(id).then(saveIfChanged()).then(Mono.fromSupplier(() -> viewOf(id)));
    }

    @Override
    public Mono<SignalDetail> signal(String id) {
        return Mono.fromSupplier(() -> {
            synchronized (lock) {
                Signal signal = signals.get(id);
                if (signal == null) {
                    throw new NoSuchElementException("There is no signal " + id + ".");
                }
                Watching one = known(signal.watchId());
                return new SignalDetail(signal, view(one), SignalBrief.prompt(signal, one.watch));
            }
        });
    }

    @Override
    public Mono<Signal> mark(String id, String state, String session) {
        return Mono.defer(() -> {
            Signal marked;
            synchronized (lock) {
                Signal signal = signals.get(id);
                if (signal == null) {
                    throw new NoSuchElementException("There is no signal " + id + ".");
                }
                if (state == null || !Signal.STATES.contains(state)) {
                    throw new IllegalArgumentException("A signal is " + String.join(", ", Signal.STATES) + ".");
                }
                String from = session == null ? "" : session.strip();
                String kept = !Signal.TRIAGED.equals(state) ? null
                        : from.isEmpty() ? signal.session()
                        : from.length() > MAX_SESSION_CHARS ? from.substring(0, MAX_SESSION_CHARS) : from;
                marked = signal.withState(state, kept);
                signals.put(id, marked);
                unsaved = true;
            }
            return saveIfChanged().thenReturn(marked);
        });
    }

    @Override
    public Mono<LogPage> logs(String watchId, long after, String pod) {
        return Mono.fromSupplier(() -> {
            synchronized (lock) {
                Watching one = known(watchId);
                String only = pod == null || pod.isBlank() ? null : pod.strip();
                List<LogLine> lines = new ArrayList<>();
                Set<String> pods = new TreeSet<>();
                for (LogLine line : one.buffer) {
                    pods.add(line.pod());
                    if (line.seq() > after && (only == null || only.equals(line.pod()))) {
                        lines.add(line);
                    }
                }
                if (lines.size() > PAGE_LINES) {
                    lines = new ArrayList<>(lines.subList(lines.size() - PAGE_LINES, lines.size()));
                }
                return new LogPage(lines, one.sequence, List.copyOf(pods));
            }
        });
    }

    // ── one look ─────────────────────────────────────────────────────────────

    /** Looks at one watch. Two calls at once share one look. Ends when the look has. */
    private Mono<Void> look(String id) {
        return Mono.defer(() -> {
            synchronized (lock) {
                Watching one = known(id);
                if (one.looking == null) {
                    one.looking = looking(one).doFinally(signal -> {
                        synchronized (lock) {
                            one.looking = null;
                        }
                    }).cache();
                }
                return one.looking;
            }
        });
    }

    private Mono<Void> looking(Watching one) {
        Watch watch = one.watch;
        return Mono.defer(() -> clusters.runQuietly(podsCommand(watch), TABLE_CHARS))
                .flatMap(answer -> {
                    Instant now = clock.instant();
                    if (answer.kind() != OcOutcome.Kind.OK) {
                        failed(one, answer, now);
                        return Mono.<Void>empty();
                    }
                    List<PodState> pods = PodState.parse(answer.text());
                    return clusters.runQuietly(eventsCommand(watch), TABLE_CHARS)
                            // a login that may not read events can still watch pods and logs
                            .map(events -> events.kind() == OcOutcome.Kind.OK ? ClusterEvent.parse(events.text())
                                    : List.<ClusterEvent>of())
                            .flatMap(events -> {
                                Plan plan;
                                synchronized (lock) {
                                    plan = plan(one, pods, now);
                                }
                                return Flux.fromIterable(plan.reads())
                                        .flatMapSequential(read -> read(watch, read), LOGS_AT_ONCE)
                                        .collectList()
                                        .doOnNext(results -> conclude(one, pods, events, plan, results, now))
                                        .then();
                            });
                })
                .onErrorResume(error -> {
                    log.warn("looking at {} failed: {}", watch.where(), error.toString());
                    synchronized (lock) {
                        fail(one, WatchView.FAILING, "The look failed: " + error.getMessage(), clock.instant());
                    }
                    return Mono.empty();
                });
    }

    private static List<String> podsCommand(Watch watch) {
        List<String> args = new ArrayList<>(List.of("get", "pods", "-n", watch.namespace(), "--context",
                watch.context(), "--no-headers", "-o", PodState.COLUMNS));
        if (watch.selector() != null) {
            args.add("-l");
            args.add(watch.selector());
        }
        return args;
    }

    private static List<String> eventsCommand(Watch watch) {
        return List.of("get", "events", "-n", watch.namespace(), "--context", watch.context(), "--no-headers",
                "--field-selector", "type=Warning", "-o", ClusterEvent.COLUMNS);
    }

    /** Which pods' logs this look reads, loudest first; the quiet ones take turns. */
    private Plan plan(Watching one, List<PodState> pods, Instant now) {
        List<Sighting> podSightings = Sightings.ofPods(pods, one.restarts, now);
        Map<String, Sighting> primaries = new LinkedHashMap<>();
        Map<String, Sighting> byPod = new HashMap<>();
        for (Sighting sighting : podSightings) {
            primaries.putIfAbsent(sighting.workload(), sighting);
            byPod.putIfAbsent(sighting.pod(), sighting);
        }
        List<PodState> loud = new ArrayList<>();
        List<PodState> quiet = new ArrayList<>();
        for (PodState pod : pods) {
            boolean nothingRan = pod.restarts() == 0 && (!"Running".equals(pod.phase())
                    || pod.waiting().stream().anyMatch(NOT_STARTED::contains));
            if (nothingRan) {
                continue;
            }
            (pod.unhealthy() || byPod.containsKey(pod.name()) ? loud : quiet).add(pod);
        }
        loud.sort(Comparator.comparingInt(PodState::restarts).reversed());
        List<PodState> chosen = new ArrayList<>(loud.subList(0, Math.min(podsPerLook, loud.size())));
        int room = podsPerLook - chosen.size();
        if (room > 0 && !quiet.isEmpty()) {
            if (quiet.size() <= room) {
                chosen.addAll(quiet);
                one.rotation = 0;
            } else {
                int from = one.rotation % quiet.size();
                for (int i = 0; i < room; i++) {
                    chosen.add(quiet.get((from + i) % quiet.size()));
                }
                one.rotation = (from + room) % quiet.size();
            }
        }
        List<LogRead> reads = new ArrayList<>();
        for (PodState pod : chosen) {
            Sighting primary = byPod.get(pod.name());
            boolean restarted = primary != null && pod.restarting() != null && pod.restarts() > 0
                    && Set.of(Signal.CRASH_LOOP, Signal.OOM_KILLED, Signal.RESTARTS).contains(primary.kind())
                    && !Objects.equals(one.previousRead.get(pod.name()), pod.restarts());
            reads.add(new LogRead(pod, one.newestLine.get(pod.name()), primary, restarted));
        }
        return new Plan(podSightings, primaries, reads);
    }

    private Mono<LogResult> read(Watch watch, LogRead read) {
        String pod = read.pod().name();
        List<String> args = new ArrayList<>(List.of("logs", pod, "-n", watch.namespace(), "--context", watch.context(),
                "--all-containers", "--prefix", "--timestamps"));
        if (read.since() == null) {
            args.add("--tail=" + tailLines);
        } else {
            args.add("--since-time=" + read.since());
            args.add("--tail=" + CATCH_UP_LINES);
        }
        Mono<List<LogLine>> now = clusters.runQuietly(args, LOG_CHARS).map(answer -> written(answer, pod));
        if (!read.previous()) {
            return now.map(lines -> new LogResult(read, lines, List.of()));
        }
        // what the container wrote before it was restarted is usually the line that says why
        List<String> before = List.of("logs", pod, "-c", read.pod().restarting(), "--previous", "-n", watch.namespace(),
                "--context", watch.context(), "--prefix", "--timestamps", "--tail=" + PREVIOUS_LINES);
        return now.flatMap(lines -> clusters.runQuietly(before, LOG_CHARS)
                .map(answer -> new LogResult(read, lines, written(answer, pod))));
    }

    /**
     * The lines a container wrote. With {@code --prefix} every one of them names its pod and its
     * container, so anything else in the output is {@code oc} talking, and is left out.
     */
    private static List<LogLine> written(OcOutcome answer, String pod) {
        return LogLine.parse(answer.text(), pod).stream().filter(line -> line.container() != null).toList();
    }

    private void conclude(Watching one, List<PodState> pods, List<ClusterEvent> events, Plan plan,
            List<LogResult> results, Instant now) {
        synchronized (lock) {
            Watch watch = one.watch;
            if (watching.get(watch.id()) != one) {
                // removed while it was being looked at
                return;
            }
            List<Sighting> sightings = new ArrayList<>(plan.podSightings());

            Set<String> names = pods.stream().map(PodState::name).collect(Collectors.toSet());
            List<ClusterEvent> mine = events;
            if (watch.selector() != null) {
                // events cannot be asked for by label: keep the ones about what the selector chose
                Set<String> workloads = pods.stream().map(PodState::workload).collect(Collectors.toSet());
                mine = events.stream()
                        .filter(event -> event.aboutPod() ? names.contains(event.name())
                                : workloads.stream().anyMatch(workload -> event.name().startsWith(workload)))
                        .toList();
            }
            sightings.addAll(Sightings.ofEvents(mine, one.events, now, plan.primaries()));
            one.events = Sightings.seen(mine);

            List<LogLine> fresh = new ArrayList<>();
            for (LogResult result : results) {
                String pod = result.read().pod().name();
                List<LogLine> unread = new ArrayList<>();
                for (LogLine line : result.lines()) {
                    if (one.read.add(line.identity())) {
                        unread.add(line);
                    }
                }
                // a pod read for the first time shows its tail, and only what it wrote lately counts
                Instant notBefore = result.read().since() == null ? now.minus(Sightings.RECENT) : null;
                Sightings.Read found = Sightings.ofLogs(unread, one.patterns, now, notBefore);
                fresh.addAll(found.lines());
                sightings.addAll(found.sightings());
                result.lines().stream().map(LogLine::at).filter(Objects::nonNull).max(Comparator.naturalOrder())
                        .ifPresent(newest -> one.newestLine.merge(pod, newest,
                                (old, latest) -> latest.isAfter(old) ? latest : old));
                Sighting primary = result.read().primary();
                if (result.read().previous()) {
                    one.previousRead.put(pod, result.read().pod().restarts());
                    if (!result.before().isEmpty()) {
                        List<String> lines = new ArrayList<>();
                        lines.add("before the last restart, " + result.read().pod().restarting() + " wrote:");
                        result.before().forEach(line -> lines.add(line.text()));
                        sightings.add(Sighting.evidence(primary.kind(), primary.severity(), primary.key(),
                                primary.title(), primary.workload(), pod, now, lines));
                    }
                }
            }
            keep(one, fresh);

            for (Sighting sighting : sightings) {
                String id = signalId(watch.id(), sighting.key());
                Signal known = signals.get(id);
                if (known != null) {
                    Signal again = known.seenAgain(sighting);
                    if (!again.equals(known)) {
                        signals.put(id, again);
                        unsaved = true;
                    }
                } else if (!sighting.evidence()) {
                    signals.put(id, Signal.raised(id, watch.id(), sighting));
                    unsaved = true;
                    log.info("watch {} raised a signal: {} {}", watch.where(), sighting.kind(), sighting.title());
                }
            }
            forget(now);

            one.restarts.clear();
            pods.forEach(pod -> one.restarts.put(pod.name(), pod.restarts()));
            one.newestLine.keySet().retainAll(names);
            one.previousRead.keySet().retainAll(names);
            one.pods = pods.size();
            one.unhealthy = (int) pods.stream().filter(PodState::unhealthy).count();
            one.state = WatchView.OK;
            one.problem = null;
            one.checkedAt = now;
            one.failures = 0;
            one.notBefore = null;
        }
    }

    /** Puts new lines in the buffer in the order they were written, and lets the oldest go. */
    private void keep(Watching one, List<LogLine> fresh) {
        fresh.sort(Comparator.comparing(LogLine::at, Comparator.nullsLast(Comparator.naturalOrder())));
        for (LogLine line : fresh) {
            one.buffer.addLast(line.withSeq(++one.sequence));
        }
        while (one.buffer.size() > bufferLines) {
            one.buffer.removeFirst();
        }
        Iterator<Long> oldest = one.read.iterator();
        while (one.read.size() > REMEMBERED_LINES && oldest.hasNext()) {
            oldest.next();
            oldest.remove();
        }
    }

    /** Lets go of signals nobody needs any more, and of the oldest when there are too many. */
    private void forget(Instant now) {
        boolean gone = signals.values().removeIf(signal -> {
            Duration quiet = Duration.between(signal.lastSeen(), now);
            return quiet.compareTo(FORGET_AFTER) > 0
                    || (Signal.DISMISSED.equals(signal.state()) && quiet.compareTo(FORGET_DISMISSED_AFTER) > 0);
        });
        if (signals.size() > MAX_SIGNALS) {
            List<Signal> leastWanted = signals.values().stream()
                    .sorted(Comparator.comparing((Signal signal) -> Signal.OPEN.equals(signal.state()))
                            .thenComparing(signal -> Signal.rank(signal.severity()))
                            .thenComparing(Signal::lastSeen))
                    .limit(signals.size() - MAX_SIGNALS)
                    .toList();
            leastWanted.forEach(signal -> signals.remove(signal.id()));
            gone = true;
        }
        unsaved |= gone;
    }

    private void failed(Watching one, OcOutcome answer, Instant now) {
        synchronized (lock) {
            String text = answer.text() == null ? "" : answer.text();
            if (text.contains(LOGIN_GONE)) {
                fail(one, WatchView.LOGIN_EXPIRED, "Your login for " + one.watch.cluster() + " has expired. Sign in "
                        + "again from the Clusters menu of the prompt box, then press Look now.", now);
            } else {
                fail(one, WatchView.FAILING, reason(answer, one.watch), now);
            }
        }
    }

    private void fail(Watching one, String state, String problem, Instant now) {
        one.state = state;
        one.problem = problem.length() > MAX_PROBLEM_CHARS ? problem.substring(0, MAX_PROBLEM_CHARS - 1) + "…" : problem;
        one.checkedAt = now;
        one.failures++;
        // a watch that cannot look does not keep trying at full pace
        Duration base = poll.isZero() ? Duration.ofSeconds(30) : poll;
        Duration wait = base.multipliedBy(1L << Math.min(one.failures, 6));
        one.notBefore = now.plus(wait.compareTo(LONGEST_WAIT) > 0 ? LONGEST_WAIT : wait);
    }

    /** Why a command did not work, in a sentence for the person. */
    private static String reason(OcOutcome answer, Watch watch) {
        String text = answer.text() == null ? "" : answer.text();
        if (answer.kind() == OcOutcome.Kind.BLOCKED) {
            return text.replace("BLOCKED: ", "").replace("\nNothing was run.", "").strip();
        }
        if (text.contains("oc command is not installed")) {
            return "The oc command was not found on this Mac.";
        }
        if (text.contains("[stopped: no result")) {
            return "The cluster " + watch.cluster() + " did not answer in time.";
        }
        String said = text.lines()
                .filter(line -> !line.isBlank() && !line.startsWith("$ ") && !line.startsWith("[")
                        && !line.equals("(no output)"))
                .findFirst().orElse("oc failed and gave no reason.").strip();
        if (said.toLowerCase(java.util.Locale.ROOT).contains("forbidden")) {
            return "Your login may not read the pods of " + watch.namespace() + " on " + watch.cluster() + ": " + said;
        }
        return said;
    }

    // ── small things ─────────────────────────────────────────────────────────

    private Watching known(String id) {
        Watching one = id == null ? null : watching.get(id);
        if (one == null) {
            throw new NoSuchElementException("There is no watch " + id + ".");
        }
        return one;
    }

    private WatchView viewOf(String id) {
        synchronized (lock) {
            return view(known(id));
        }
    }

    private WatchView view(Watching one) {
        Watch watch = one.watch;
        int open = (int) signals.values().stream()
                .filter(signal -> watch.id().equals(signal.watchId()) && Signal.OPEN.equals(signal.state())).count();
        return new WatchView(watch.id(), watch.context(), watch.cluster(), watch.namespace(), watch.selector(),
                watch.patterns(), watch.paused(), watch.createdAt(), watch.paused() ? WatchView.PAUSED : one.state,
                watch.paused() ? null : one.problem, one.checkedAt, one.pods, one.unhealthy, open);
    }

    /** Writes the watches and signals to disk when they changed. A failure is logged, and the next change tries again. */
    private Mono<Void> saveIfChanged() {
        return Mono.fromRunnable(() -> {
            WatchStorePort.Kept kept;
            synchronized (lock) {
                if (!unsaved) {
                    return;
                }
                unsaved = false;
                kept = new WatchStorePort.Kept(watching.values().stream().map(one -> one.watch).toList(),
                        List.copyOf(signals.values()));
            }
            try {
                store.save(kept);
            } catch (RuntimeException e) {
                log.warn("the watches could not be saved: {}", e.toString());
                synchronized (lock) {
                    unsaved = true;
                }
            }
        }).subscribeOn(Schedulers.boundedElastic()).then();
    }

    /** The same fault of the same watch always has the same id, also after the app was restarted. */
    static String signalId(String watchId, String key) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((watchId + "\n" + key).getBytes(StandardCharsets.UTF_8));
            return "s_" + HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<Pattern> compiled(List<String> patterns) {
        List<Pattern> compiled = new ArrayList<>();
        for (String pattern : patterns) {
            try {
                compiled.add(Pattern.compile(pattern));
            } catch (PatternSyntaxException e) {
                // a pattern from a file someone edited by hand: the watch goes on without it
            }
        }
        return compiled;
    }
}
