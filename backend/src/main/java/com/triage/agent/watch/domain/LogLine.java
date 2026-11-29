package com.triage.agent.watch.domain;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One line a container wrote.
 *
 * @param seq   its place in the watch's buffer, counted up from 1; 0 until it is in the buffer
 * @param at    when the container wrote it, by the cluster's clock; null when the line carried no time
 * @param error it reads as an error, see {@link LogDetector}
 */
public record LogLine(long seq, Instant at, String pod, String container, String text, boolean error) {

    /** What {@code oc logs --prefix} puts before each line. */
    private static final Pattern PREFIX = Pattern.compile("^\\[pod/([^/\\]]+)/([^\\]]+)\\] ?");
    /** What {@code oc logs --timestamps} puts before each line. */
    private static final Pattern TIME = Pattern.compile(
            "^(\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d(?:\\.\\d+)?(?:Z|[+-]\\d\\d:\\d\\d)) ?");
    /** What the app or {@code oc} itself adds around a command's output: not something a container wrote. */
    private static final Pattern NOT_A_LOG = Pattern.compile(
            "^(?:\\$ oc |\\[output cut:|\\[exit code |\\[stopped:|\\(no output\\)$|The login for this cluster|"
                    + "error: |Error from server|Defaulted container |Found \\d+ pods, using pod/)");

    public static final int MAX_TEXT_CHARS = 2000;

    public LogLine withSeq(long number) {
        return new LogLine(number, at, pod, container, text, error);
    }

    public LogLine asError() {
        return error ? this : new LogLine(seq, at, pod, container, text, true);
    }

    /** What tells this line from every other one, so that a line read twice is kept once. */
    public long identity() {
        long hash = 1125899906842597L;
        for (String part : new String[] { pod, container, at == null ? "" : at.toString(), text }) {
            String value = part == null ? "" : part;
            for (int i = 0; i < value.length(); i++) {
                hash = 31 * hash + value.charAt(i);
            }
            hash = 31 * hash + 7;
        }
        return hash;
    }

    /**
     * Reads what {@code oc logs <pod> --all-containers --prefix --timestamps} printed.
     *
     * @param pod the pod that was asked for, used for a line that names none
     */
    public static List<LogLine> parse(String output, String pod) {
        List<LogLine> lines = new ArrayList<>();
        if (output == null) {
            return lines;
        }
        for (String raw : output.lines().toList()) {
            String rest = raw;
            String from = pod;
            String container = null;
            Matcher prefix = PREFIX.matcher(rest);
            if (prefix.find()) {
                from = prefix.group(1);
                container = prefix.group(2);
                rest = rest.substring(prefix.end());
            } else if (NOT_A_LOG.matcher(rest).find()) {
                continue;
            }
            Instant at = null;
            Matcher time = TIME.matcher(rest);
            if (time.find()) {
                try {
                    at = OffsetDateTime.parse(time.group(1)).toInstant();
                    rest = rest.substring(time.end());
                } catch (DateTimeParseException e) {
                    // looks like a time and is not one: it stays part of the line
                }
            }
            if (rest.isBlank()) {
                continue;
            }
            String text = rest.length() > MAX_TEXT_CHARS ? rest.substring(0, MAX_TEXT_CHARS) + "…" : rest;
            lines.add(new LogLine(0, at, from, container, text, false));
        }
        return lines;
    }
}
