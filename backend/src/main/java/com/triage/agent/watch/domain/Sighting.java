package com.triage.agent.watch.domain;

import java.time.Instant;
import java.util.List;

/**
 * Trouble seen in one look at a namespace, before it is folded into a {@link Signal}.
 *
 * @param key      what makes two sightings the same fault: the same key is the same signal
 * @param first    when it first happened in this look
 * @param at       when it last happened in this look
 * @param times    how many times it happened in this look; 0 when it is still there and nothing new happened
 * @param lines    the lines that show it, in order
 * @param evidence it only adds lines to a signal: it does not rename it, and its lines are added to
 *                 the ones the signal has instead of taking their place
 */
public record Sighting(String kind, String severity, String key, String title, String workload, String pod,
        String container, Instant first, Instant at, int times, List<String> lines, boolean evidence) {

    public Sighting {
        lines = lines == null ? List.of() : List.copyOf(lines);
    }

    /** Something about a pod or an object that holds at one moment. */
    public static Sighting now(String kind, String severity, String key, String title, String workload, String pod,
            String container, Instant at, int times, List<String> lines) {
        return new Sighting(kind, severity, key, title, workload, pod, container, at, at, times, lines, false);
    }

    /** Lines that belong to a signal another sighting raises. */
    public static Sighting evidence(String kind, String severity, String key, String title, String workload,
            String pod, Instant at, List<String> lines) {
        return new Sighting(kind, severity, key, title, workload, pod, null, at, at, 0, lines, true);
    }
}
