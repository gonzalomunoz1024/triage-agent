package com.triage.agent.watch.domain;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * One warning event of a namespace, as one row of {@code oc get events} with {@link #COLUMNS} says it.
 *
 * @param at     when it last happened; null when the cluster did not say
 * @param kind   the kind of object it is about, for example {@code Pod}
 * @param name   that object's name
 * @param count  how many times the cluster has counted it; 1 when it did not say
 */
public record ClusterEvent(Instant at, String reason, String kind, String name, int count, String message) {

    /** One row per event, with no headers. The message comes last because it is the only cell with spaces in it. */
    public static final String COLUMNS = "custom-columns=T:.lastTimestamp,E:.eventTime,R:.reason"
            + ",K:.involvedObject.kind,N:.involvedObject.name,C:.count,M:.message";

    private static final int CELLS = 7;
    private static final String NONE = "<none>";

    /** What tells this event from another one: the same reason about the same object. */
    public String key() {
        return reason + "|" + kind + "/" + name;
    }

    public boolean aboutPod() {
        return "Pod".equalsIgnoreCase(kind);
    }

    /** The workload it is about, when it is about a pod; otherwise the object itself. */
    public String workload() {
        return aboutPod() ? Workloads.of(name) : name;
    }

    public static List<ClusterEvent> parse(String table) {
        List<ClusterEvent> events = new ArrayList<>();
        if (table == null) {
            return events;
        }
        for (String line : table.lines().toList()) {
            if (line.startsWith("$ ") || line.startsWith("[")) {
                continue;
            }
            String[] cells = line.trim().split("\\s+", CELLS);
            if (cells.length < CELLS - 1) {
                continue;
            }
            Instant last = time(cells[0]);
            Instant eventTime = time(cells[1]);
            if ((last == null && !NONE.equals(cells[0])) || (eventTime == null && !NONE.equals(cells[1]))) {
                // a cell that is neither a time nor empty: not a row of this table
                continue;
            }
            Instant at = last != null ? last : eventTime;
            int count;
            try {
                count = NONE.equals(cells[5]) ? 1 : Math.max(1, Integer.parseInt(cells[5]));
            } catch (NumberFormatException e) {
                continue;
            }
            String message = cells.length == CELLS ? cells[6].strip() : "";
            events.add(new ClusterEvent(at, cells[2], cells[3], cells[4], count, NONE.equals(message) ? "" : message));
        }
        return events;
    }

    private static Instant time(String cell) {
        if (cell == null || NONE.equals(cell)) {
            return null;
        }
        try {
            return OffsetDateTime.parse(cell).toInstant();
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
