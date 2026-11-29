package com.triage.agent.watch.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Turns what one look at a namespace read (pod states, warning events, new log lines) into
 * {@link Sighting}s. Nothing here keeps state: what was known before the look is passed in.
 */
public final class Sightings {

    /**
     * How far back the first look at something counts. A watch is about what goes wrong from now on:
     * an error a pod logged an hour before it was first read is history, not a signal.
     */
    public static final Duration RECENT = Duration.ofMinutes(15);
    static final int MAX_LINE_CHARS = 400;
    static final int MAX_MESSAGE_CHARS = 140;

    private static final Set<String> IMAGE_WAITS = Set.of("ImagePullBackOff", "ErrImagePull", "InvalidImageName",
            "ImageInspectError", "ErrImageNeverPull");
    private static final Set<String> CONFIG_WAITS = Set.of("CreateContainerConfigError", "CreateContainerError",
            "RunContainerError");
    /** Warning events that say what a restarting container already says. */
    private static final Set<String> RESTART_EVENTS = Set.of("BackOff", "Unhealthy", "CrashLoopBackOff");
    private static final Set<String> IMAGE_EVENTS = Set.of("Failed", "ErrImagePull", "ImagePullBackOff", "BackOff",
            "InspectFailed", "ErrImageNeverPull");
    private static final Set<String> CONFIG_EVENTS = Set.of("Failed", "CreateContainerConfigError",
            "CreateContainerError");

    /**
     * What a look last saw of one event.
     *
     * @param count how many times the cluster had counted it
     * @param at    when it had last happened; null when the cluster did not say
     */
    public record EventSeen(int count, Instant at) {
    }

    /**
     * What one pod's new lines hold.
     *
     * @param lines     the same lines, in the same order, with the ones that are part of an error marked
     * @param sightings the trouble in them
     */
    public record Read(List<LogLine> lines, List<Sighting> sightings) {
    }

    private Sightings() {
    }

    // ── pods ─────────────────────────────────────────────────────────────────

    /**
     * @param restartsBefore each pod's restart count at the look before this one; a pod that is not in
     *                       it is seen for the first time
     */
    public static List<Sighting> ofPods(List<PodState> pods, Map<String, Integer> restartsBefore, Instant now) {
        List<Sighting> sightings = new ArrayList<>();
        for (PodState pod : pods) {
            Integer before = restartsBefore.get(pod.name());
            int more = before == null ? 0 : Math.max(0, pod.restarts() - before);
            boolean outOfMemory = pod.lastExit().contains("OOMKilled");
            String workload = pod.workload();
            List<String> lines = List.of(describe(pod));
            if (pod.waitingFor("CrashLoopBackOff")) {
                if (outOfMemory) {
                    sightings.add(Sighting.now(Signal.OOM_KILLED, Signal.CRITICAL, Signal.OOM_KILLED + "|" + workload,
                            workload + " keeps running out of memory" + restarts(pod), workload, pod.name(),
                            pod.restarting(), now, more, lines));
                } else {
                    sightings.add(Sighting.now(Signal.CRASH_LOOP, Signal.CRITICAL, Signal.CRASH_LOOP + "|" + workload,
                            workload + " is crash looping" + restarts(pod), workload, pod.name(), pod.restarting(),
                            now, more, lines));
                }
            } else if (waitingForOneOf(pod, IMAGE_WAITS)) {
                sightings.add(Sighting.now(Signal.IMAGE_PULL, Signal.WARNING, Signal.IMAGE_PULL + "|" + workload,
                        workload + " cannot pull its image", workload, pod.name(), null, now, 0, lines));
            } else if (waitingForOneOf(pod, CONFIG_WAITS)) {
                sightings.add(Sighting.now(Signal.CONFIG_ERROR, Signal.WARNING, Signal.CONFIG_ERROR + "|" + workload,
                        workload + " cannot start a container (" + String.join(", ", pod.waiting()) + ")", workload,
                        pod.name(), null, now, 0, lines));
            } else if (outOfMemory && (more > 0 || before == null)) {
                // killed while the watch was looking is happening now; found that way is worth a look
                sightings.add(Sighting.now(Signal.OOM_KILLED, more > 0 ? Signal.CRITICAL : Signal.WARNING,
                        Signal.OOM_KILLED + "|" + workload, workload + " was killed for running out of memory"
                                + restarts(pod),
                        workload, pod.name(), pod.restarting(), now, more, lines));
            } else if (more > 0) {
                sightings.add(Sighting.now(Signal.RESTARTS, Signal.WARNING, Signal.RESTARTS + "|" + workload,
                        workload + " restarted" + (more == 1 ? "" : " " + more + " times"), workload, pod.name(),
                        pod.restarting(), now, more, lines));
            }
        }
        return sightings;
    }

    private static boolean waitingForOneOf(PodState pod, Set<String> reasons) {
        return pod.waiting().stream().anyMatch(reasons::contains);
    }

    private static String restarts(PodState pod) {
        return pod.restarts() == 0 ? "" : " (" + pod.restarts() + (pod.restarts() == 1 ? " restart)" : " restarts)");
    }

    /** One pod in one line, the way a person would say what {@code oc get pods} shows. */
    static String describe(PodState pod) {
        StringBuilder line = new StringBuilder("pod ").append(pod.name()).append(": ").append(pod.phase());
        if (!pod.ready()) {
            line.append(", not ready");
        }
        if (!pod.waiting().isEmpty()) {
            line.append(", waiting: ").append(String.join(", ", pod.waiting()));
        }
        if (pod.restarts() > 0) {
            line.append(", ").append(pod.restarts()).append(pod.restarts() == 1 ? " restart" : " restarts");
            if (pod.restarting() != null) {
                line.append(" of container ").append(pod.restarting());
            }
        }
        if (!pod.lastExit().isEmpty()) {
            line.append(", last exit: ").append(String.join(", ", pod.lastExit()));
        }
        return line.toString();
    }

    // ── events ───────────────────────────────────────────────────────────────

    /**
     * @param before    what the look before this one saw of each event, by {@link ClusterEvent#key()}
     * @param primaries what the pods of each workload already said in this look: an event that only
     *                  repeats it becomes a line of that signal instead of a signal of its own
     */
    public static List<Sighting> ofEvents(List<ClusterEvent> events, Map<String, EventSeen> before, Instant now,
            Map<String, Sighting> primaries) {
        List<Sighting> sightings = new ArrayList<>();
        for (ClusterEvent event : events) {
            int times = newOccurrences(event, before.get(event.key()), now);
            if (times == 0) {
                continue;
            }
            Instant at = event.at() == null ? now : event.at();
            String workload = event.workload();
            String pod = event.aboutPod() ? event.name() : null;
            Sighting primary = primaries.get(workload);
            if (primary != null && repeats(event, primary.kind())) {
                sightings.add(Sighting.evidence(primary.kind(), primary.severity(), primary.key(), primary.title(),
                        workload, pod, at, List.of(line(event, false))));
            } else if ("Unhealthy".equals(event.reason())) {
                sightings.add(new Sighting(Signal.PROBE_FAILED, Signal.WARNING, Signal.PROBE_FAILED + "|" + workload,
                        workload + ": " + shorten(event.message().isEmpty() ? "a probe is failing" : event.message()),
                        workload, pod, null, at, at, times, List.of(line(event, true)), false));
            } else {
                sightings.add(new Sighting(Signal.EVENT, Signal.WARNING,
                        Signal.EVENT + "|" + event.reason() + "|" + workload,
                        event.reason() + " on " + workload
                                + (event.message().isEmpty() ? "" : ": " + shorten(event.message())),
                        workload, pod, null, at, at, times, List.of(line(event, true)), false));
            }
        }
        return sightings;
    }

    /** What the next look should be told this one saw. */
    public static Map<String, EventSeen> seen(List<ClusterEvent> events) {
        Map<String, EventSeen> seen = new LinkedHashMap<>();
        for (ClusterEvent event : events) {
            seen.put(event.key(), new EventSeen(event.count(), event.at()));
        }
        return seen;
    }

    private static int newOccurrences(ClusterEvent event, EventSeen seen, Instant now) {
        if (seen == null) {
            // never seen: new when it happened lately. One without a time cannot be placed, so it is not counted.
            return event.at() != null && !event.at().isBefore(now.minus(RECENT)) ? 1 : 0;
        }
        if (event.count() > seen.count()) {
            return event.count() - seen.count();
        }
        return event.at() != null && seen.at() != null && event.at().isAfter(seen.at()) ? 1 : 0;
    }

    private static boolean repeats(ClusterEvent event, String kind) {
        return switch (kind) {
            case Signal.CRASH_LOOP, Signal.OOM_KILLED, Signal.RESTARTS -> RESTART_EVENTS.contains(event.reason());
            case Signal.IMAGE_PULL -> IMAGE_EVENTS.contains(event.reason());
            case Signal.CONFIG_ERROR -> CONFIG_EVENTS.contains(event.reason());
            default -> false;
        };
    }

    /**
     * @param withCount with the time and the count, which change every time it happens. They are left
     *                  out where the line is added to lines a signal already has, so that the same
     *                  event is one line however often it repeats.
     */
    static String line(ClusterEvent event, boolean withCount) {
        StringBuilder line = new StringBuilder();
        if (withCount && event.at() != null) {
            line.append(event.at()).append(' ');
        }
        line.append(event.reason()).append(' ').append(event.kind().toLowerCase(java.util.Locale.ROOT)).append('/')
                .append(event.name());
        if (withCount && event.count() > 1) {
            line.append(" (x").append(event.count()).append(')');
        }
        if (!event.message().isEmpty()) {
            line.append(": ").append(event.message());
        }
        return limit(line.toString(), MAX_LINE_CHARS);
    }

    // ── logs ─────────────────────────────────────────────────────────────────

    /**
     * @param fresh     lines of one pod that were not read before, in the order they were written
     * @param notBefore trouble older than this is not a signal; null when everything counts
     */
    public static Read ofLogs(List<LogLine> fresh, List<Pattern> patterns, Instant now, Instant notBefore) {
        // each container wrote its own stream: a stack trace is only a stack trace within one of them
        Map<String, List<Integer>> byContainer = new LinkedHashMap<>();
        for (int i = 0; i < fresh.size(); i++) {
            String container = fresh.get(i).container();
            byContainer.computeIfAbsent(container == null ? "" : container, key -> new ArrayList<>()).add(i);
        }
        List<LogLine> marked = new ArrayList<>(fresh);
        List<Sighting> sightings = new ArrayList<>();
        for (List<Integer> places : byContainer.values()) {
            List<LogLine> stream = places.stream().map(fresh::get).toList();
            for (LogDetector.Found found : LogDetector.detect(stream, patterns)) {
                if (Signal.ERROR.equals(found.kind())) {
                    for (int i = found.first(); i <= found.last(); i++) {
                        int place = places.get(i);
                        marked.set(place, marked.get(place).asError());
                    }
                }
                if (found.at() != null && notBefore != null && found.at().isBefore(notBefore)) {
                    continue;
                }
                LogLine head = stream.get(found.first());
                String workload = Workloads.of(head.pod());
                boolean pattern = Signal.PATTERN.equals(found.kind());
                Instant at = found.at() == null ? now : found.at();
                sightings.add(new Sighting(found.kind(),
                        pattern || found.stack() ? Signal.WARNING : Signal.INFO,
                        found.kind() + "|" + workload + "|" + found.key(), found.title(), workload, head.pod(),
                        head.container(), at, at, 1,
                        found.lines().stream().map(line -> limit(line, MAX_LINE_CHARS)).toList(), false));
            }
        }
        return new Read(marked, sightings);
    }

    private static String shorten(String text) {
        return limit(text.strip(), MAX_MESSAGE_CHARS);
    }

    private static String limit(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }
}
