package com.triage.agent.watch.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * One piece of trouble a watch found, however many times it has happened: one fault is one signal.
 *
 * @param kind      what sort of trouble, see the constants
 * @param severity  {@code critical}, {@code warning} or {@code info}
 * @param title     the trouble in one line, as the latest sighting had it
 * @param workload  the deployment (or other owner) the pod belongs to, as far as its name tells
 * @param pod       the pod it was last seen in; null for an event about something else
 * @param count     how many times it was seen: lines for a log signal, restarts or events otherwise
 * @param samples   a few lines of evidence, the most recent sighting's, already redacted
 * @param state     {@code open}, {@code triaged} once a session was started from it, or {@code dismissed}
 * @param session   the session started from it, when there is one
 */
public record Signal(String id, String watchId, String kind, String severity, String title, String workload,
        String pod, String container, Instant firstSeen, Instant lastSeen, int count, List<String> samples,
        String state, String session) {

    public static final String CRASH_LOOP = "crash_loop";
    public static final String OOM_KILLED = "oom_killed";
    public static final String IMAGE_PULL = "image_pull";
    public static final String CONFIG_ERROR = "config_error";
    public static final String RESTARTS = "restarts";
    public static final String PROBE_FAILED = "probe_failed";
    public static final String EVENT = "event";
    public static final String ERROR = "error";
    public static final String PATTERN = "pattern";

    public static final String CRITICAL = "critical";
    public static final String WARNING = "warning";
    public static final String INFO = "info";

    public static final String OPEN = "open";
    public static final String TRIAGED = "triaged";
    public static final String DISMISSED = "dismissed";

    public static final List<String> STATES = List.of(OPEN, TRIAGED, DISMISSED);

    /** How many lines of evidence a signal keeps. */
    public static final int MAX_SAMPLES = 24;
    /** An error line that keeps coming back is no longer a stray one. */
    public static final int REPEATED = 5;

    public Signal {
        samples = samples == null ? List.of() : List.copyOf(samples);
    }

    /** The signal a sighting raises when nothing like it was seen before. */
    public static Signal raised(String id, String watchId, Sighting sighting) {
        return new Signal(id, watchId, sighting.kind(), sighting.severity(), sighting.title(), sighting.workload(),
                sighting.pod(), sighting.container(), sighting.first(), sighting.at(), Math.max(1, sighting.times()),
                capped(sighting.lines()), OPEN, null);
    }

    /**
     * This signal after the same fault was seen again. Where the person left it (open, triaged,
     * dismissed) does not change: a fault they dismissed stays dismissed while it goes on.
     */
    public Signal seenAgain(Sighting sighting) {
        if (sighting.evidence()) {
            List<String> lines = new ArrayList<>(samples);
            for (String line : sighting.lines()) {
                if (!lines.contains(line)) {
                    lines.add(line);
                }
            }
            return new Signal(id, watchId, kind, severity, title, workload, pod, container, firstSeen, lastSeen,
                    count, capped(lines), state, session);
        }
        Instant last = sighting.at() != null && sighting.at().isAfter(lastSeen) ? sighting.at() : lastSeen;
        String where = sighting.pod() != null ? sighting.pod() : pod;
        if (sighting.times() == 0) {
            // still there, and nothing new happened
            return new Signal(id, watchId, kind, severity, title, workload, where, container, firstSeen, last, count,
                    samples, state, session);
        }
        int total = count + sighting.times();
        String loudest = rank(sighting.severity()) > rank(severity) ? sighting.severity() : severity;
        if (ERROR.equals(kind) && total >= REPEATED && rank(loudest) < rank(WARNING)) {
            loudest = WARNING;
        }
        return new Signal(id, watchId, kind, loudest, sighting.title(), workload, where,
                sighting.container() != null ? sighting.container() : container, firstSeen, last, total,
                capped(sighting.lines()), state, session);
    }

    private static List<String> capped(List<String> lines) {
        return lines.size() <= MAX_SAMPLES ? lines : lines.subList(0, MAX_SAMPLES);
    }

    public Signal withState(String newState, String newSession) {
        return new Signal(id, watchId, kind, severity, title, workload, pod, container, firstSeen, lastSeen, count,
                samples, newState, newSession);
    }

    /** How loud a severity is: the higher, the sooner the person should look. */
    public static int rank(String severity) {
        return CRITICAL.equals(severity) ? 2 : WARNING.equals(severity) ? 1 : 0;
    }

    /** Open and loud enough to count on the badge: a single stray error line is not. */
    public boolean needsAttention() {
        return OPEN.equals(state) && rank(severity) > 0;
    }
}
