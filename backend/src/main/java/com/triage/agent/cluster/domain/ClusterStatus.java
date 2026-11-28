package com.triage.agent.cluster.domain;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * What the app can see of the user's {@code oc} setup.
 *
 * @param contexts every kubeconfig context, which is what {@code --context} takes
 * @param problem  a sentence the user can act on when something is missing, otherwise null
 */
public record ClusterStatus(boolean ocAvailable, String ocPath, String ocVersion, String currentContext,
        List<ClusterContext> contexts, String problem) {

    /** The same contexts as the clusters a person would name: one entry per API server. */
    @JsonProperty("clusters")
    public List<ClusterLogin> clusters() {
        return ClusterLogin.group(contexts);
    }

    public static ClusterStatus missing(String problem) {
        return new ClusterStatus(false, null, null, null, List.of(), problem);
    }
}
