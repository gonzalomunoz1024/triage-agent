package com.triage.agent.cluster.domain;

import java.util.List;

/**
 * What the app can see of the user's {@code oc} setup.
 *
 * @param problem a sentence the user can act on when something is missing, otherwise null
 */
public record ClusterStatus(boolean ocAvailable, String ocPath, String ocVersion, String currentContext,
        List<ClusterContext> contexts, String problem) {

    public static ClusterStatus missing(String problem) {
        return new ClusterStatus(false, null, null, null, List.of(), problem);
    }
}
