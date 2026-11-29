package com.triage.agent.watch.domain;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

/** Writes the message a session about a signal starts with. */
public final class SignalBrief {

    private static final Map<String, String> KINDS = Map.of(
            Signal.CRASH_LOOP, "Crash loop",
            Signal.OOM_KILLED, "Out of memory",
            Signal.IMAGE_PULL, "Image pull",
            Signal.CONFIG_ERROR, "Container cannot start",
            Signal.RESTARTS, "Restarts",
            Signal.PROBE_FAILED, "Probe failing",
            Signal.EVENT, "Warning event",
            Signal.ERROR, "Log error",
            Signal.PATTERN, "A pattern of yours");

    private SignalBrief() {
    }

    /** What a kind is called on the screen and in a prompt. */
    public static String label(String kind) {
        return KINDS.getOrDefault(kind, "Signal");
    }

    /**
     * The first line is short on purpose: a session is named after it. The cluster is named by its
     * context, which is what a command takes; no token and no API URL is part of it.
     */
    public static String prompt(Signal signal, Watch watch) {
        StringBuilder text = new StringBuilder("Triage: ").append(signal.title()).append("\n\n");
        text.append("A watch on the namespace ").append(watch.namespace()).append(" of the cluster ")
                .append(watch.cluster()).append(" raised this signal. Find the cause.\n\n");
        text.append("- Kind: ").append(label(signal.kind())).append('\n');
        if (signal.workload() != null && !signal.workload().isEmpty()) {
            text.append("- Workload: ").append(signal.workload()).append('\n');
        }
        if (signal.pod() != null) {
            text.append("- Pod: ").append(signal.pod());
            if (signal.container() != null) {
                text.append(" (container ").append(signal.container()).append(')');
            }
            text.append('\n');
        }
        text.append("- First seen ").append(time(signal.firstSeen())).append(", last seen ")
                .append(time(signal.lastSeen())).append(" (UTC), seen ").append(signal.count())
                .append(signal.count() == 1 ? " time" : " times").append('\n');
        text.append("- Commands for it take: -n ").append(watch.namespace()).append(" --context ")
                .append(watch.context()).append('\n');
        if (!signal.samples().isEmpty()) {
            text.append("\nWhat the watch saw:\n\n```\n");
            for (String line : signal.samples()) {
                // a line can hold a fence of its own; it must not end this one
                text.append(line.replace("```", "'''")).append('\n');
            }
            text.append("```\n");
        }
        text.append("\nStart from that workload: the state of its pods, its events and its log. If a repository ")
                .append("of this session holds the code, name the file and the line that explain it, and say ")
                .append("what to change.");
        return text.toString();
    }

    /** To the second: a model has no use for the nanoseconds, and a person reading the prompt has less. */
    private static String time(Instant instant) {
        return instant == null ? "unknown" : instant.truncatedTo(ChronoUnit.SECONDS).toString();
    }
}
