package com.triage.agent.devin.application;

import java.util.ArrayList;
import java.util.List;

/**
 * Cuts a message that is longer than Devin takes in one message into parts that each fit. Devin
 * refuses a message of 30,000 characters or more, whatever it holds, so everything the app says to
 * Devin goes through here: evidence sent as text, the output of follow-up commands and what the
 * person typed or pasted.
 *
 * <p>Parts are cut at the end of a line. A fenced block that a cut falls in is closed in the one
 * part and opened again in the next, so output stays readable as output. Every part says where it
 * stands, and all but the last ask Devin to wait for the rest.
 */
final class LongMessage {

    /** Room kept in each part for the lines that say where it stands and for a fence closed and reopened. */
    static final int OVERHEAD = 240;
    private static final List<String> FENCES = List.of(InlineEvidence.FENCE, "```");

    private LongMessage() {
    }

    /**
     * @param limit the most characters one message may hold
     * @return the message itself when it fits, otherwise its parts in order, none longer than the limit
     */
    static List<String> split(String text, int limit) {
        if (text.length() <= limit) {
            return List.of(text);
        }
        int room = Math.max(200, limit - OVERHEAD);
        List<String> bodies = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String fence = null;
        int at = 0;
        while (at < text.length()) {
            int lineEnd = text.indexOf('\n', at);
            String line = lineEnd < 0 ? text.substring(at) : text.substring(at, lineEnd + 1);
            at += line.length();
            // a line longer than a part is cut where it has to be
            for (int from = 0; from < line.length(); from += room) {
                String unit = line.substring(from, Math.min(line.length(), from + room));
                if (current.length() > 0 && current.length() + unit.length() > room) {
                    bodies.add(closed(current, fence));
                    current = new StringBuilder(fence == null ? "" : fence + "\n");
                }
                current.append(unit);
            }
            fence = after(fence, line);
        }
        if (!current.toString().isBlank()) {
            bodies.add(current.toString().stripTrailing());
        }

        int count = bodies.size();
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            StringBuilder part = new StringBuilder();
            if (i > 0) {
                part.append("[Part ").append(i + 1).append(" of ").append(count)
                        .append(", continuing the message before this one.]\n\n");
            }
            part.append(bodies.get(i));
            if (i < count - 1) {
                part.append("\n\n[Part ").append(i + 1).append(" of ").append(count)
                        .append(". This message continues in the next one: wait for part ").append(count)
                        .append(" before you act on it.]");
            }
            parts.add(part.toString());
        }
        return parts;
    }

    /** The part as it is sent: without the blank end, and with the fence it stops in closed. */
    private static String closed(StringBuilder body, String fence) {
        String text = body.toString().stripTrailing();
        return fence == null ? text : text + "\n" + fence;
    }

    /** The fence the text is in after this line: a block opens with a fence and ends with the same one alone. */
    private static String after(String fence, String line) {
        String trimmed = line.strip();
        if (fence != null) {
            return trimmed.equals(fence) ? null : fence;
        }
        return FENCES.stream().filter(trimmed::startsWith).findFirst().orElse(null);
    }
}
