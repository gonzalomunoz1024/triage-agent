package com.triage.agent.watch.domain;

import java.util.ArrayList;
import java.util.List;

/**
 * Where one pod stands, as one row of {@code oc get pods} with {@link #COLUMNS} says it.
 *
 * @param restarts   the highest restart count among its containers
 * @param restarting the container with that count, which is the one whose previous log is worth reading
 * @param waiting    why containers are waiting, for example {@code CrashLoopBackOff}
 * @param lastExit   why containers last ended, for example {@code OOMKilled}
 */
public record PodState(String name, String phase, boolean ready, int restarts, String restarting,
        List<String> waiting, List<String> lastExit) {

    /**
     * One row per pod, with no headers. A table is asked for rather than JSON because the JSON of a
     * large namespace does not fit in one command's output. The lists hold one entry per container,
     * comma separated; a missing value is {@code <none>}.
     */
    public static final String COLUMNS = "custom-columns=N:.metadata.name,P:.status.phase"
            + ",C:.status.containerStatuses[*].name,R:.status.containerStatuses[*].ready"
            + ",X:.status.containerStatuses[*].restartCount"
            + ",W:.status.containerStatuses[*].state.waiting.reason"
            + ",T:.status.containerStatuses[*].lastState.terminated.reason"
            + ",I:.status.initContainerStatuses[*].name,J:.status.initContainerStatuses[*].restartCount";

    private static final int CELLS = 9;
    private static final String NONE = "<none>";

    public PodState {
        waiting = List.copyOf(waiting);
        lastExit = List.copyOf(lastExit);
    }

    public String workload() {
        return Workloads.of(name);
    }

    public boolean waitingFor(String... reasons) {
        for (String reason : reasons) {
            if (waiting.contains(reason)) {
                return true;
            }
        }
        return false;
    }

    /** Something is visibly wrong with it now: its log is read before a healthy pod's. */
    public boolean unhealthy() {
        return !ready || !waiting.isEmpty() || "Failed".equals(phase) || "Unknown".equals(phase);
    }

    /** Reads the table. Lines that are not a row of it (what {@code oc} or the app added) are left out. */
    public static List<PodState> parse(String table) {
        List<PodState> pods = new ArrayList<>();
        if (table == null) {
            return pods;
        }
        for (String line : table.lines().toList()) {
            if (line.startsWith("$ ") || line.startsWith("[")) {
                continue;
            }
            String[] cells = line.trim().split("\\s+");
            if (cells.length != CELLS) {
                continue;
            }
            List<String> names = list(cells[2]);
            List<String> ready = list(cells[3]);
            List<String> restarts = list(cells[4]);
            List<String> initNames = list(cells[7]);
            List<String> initRestarts = list(cells[8]);
            int most = 0;
            String restarting = null;
            for (int i = 0; i < names.size(); i++) {
                int count = number(restarts, i);
                if (count > most) {
                    most = count;
                    restarting = names.get(i);
                }
            }
            for (int i = 0; i < initNames.size(); i++) {
                int count = number(initRestarts, i);
                if (count > most) {
                    most = count;
                    restarting = initNames.get(i);
                }
            }
            boolean allReady = !names.isEmpty() && ready.size() == names.size() && ready.stream().allMatch("true"::equals);
            // a pod that ran to its end is not unready, it is finished
            boolean finished = "Succeeded".equals(cells[1]);
            pods.add(new PodState(cells[0], cells[1], allReady || finished, most, restarting, distinct(cells[5]),
                    distinct(cells[6])));
        }
        return pods;
    }

    private static List<String> list(String cell) {
        return NONE.equals(cell) || cell.isEmpty() ? List.of() : List.of(cell.split(","));
    }

    private static List<String> distinct(String cell) {
        return list(cell).stream().filter(value -> !NONE.equals(value)).distinct().toList();
    }

    private static int number(List<String> values, int index) {
        try {
            return index < values.size() ? Integer.parseInt(values.get(index)) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
