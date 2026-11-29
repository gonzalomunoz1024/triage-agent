package com.triage.agent.devin.domain;

import java.util.ArrayList;
import java.util.List;

/**
 * Where on OpenShift the problem shows. Everything is optional: with no namespace the app collects
 * no cluster evidence at all.
 *
 * @param context   the oc context (cluster login) to use; null for the current one
 * @param namespace the namespace (project)
 * @param workload  what to look at, separated by spaces or commas: a deployment name, {@code kind/name}
 *                  (statefulset, daemonset, deploymentconfig, job, pod), a pod name, or a label selector
 *                  such as {@code app=checkout,tier=web}; null for the whole namespace, where unhealthy
 *                  pods are picked
 * @param since     how far back logs go, for example {@code 1h}; null for the last lines only
 * @param environment the environment's name as the team says it, for example {@code test / uat}; only told
 *                    to Devin
 * @param valuesFile  the file in the deploy repository that holds this environment's settings, for example
 *                    {@code k8s-cd/releases/test/uat/ocp-east/values.yaml}; only told to Devin
 */
public record ClusterTarget(String context, String namespace, String workload, String since, String environment,
        String valuesFile) {

    public ClusterTarget {
        context = blankToNull(context);
        namespace = blankToNull(namespace);
        workload = blankToNull(workload);
        since = blankToNull(since);
        environment = blankToNull(environment);
        valuesFile = blankToNull(valuesFile);
    }

    public static ClusterTarget of(String context, String namespace, String workload, String since) {
        return new ClusterTarget(context, namespace, workload, since, null, null);
    }

    public static ClusterTarget none() {
        return new ClusterTarget(null, null, null, null, null, null);
    }

    /** The same place, looking at {@code workloads} (space separated). */
    public ClusterTarget withWorkload(String workloads) {
        return new ClusterTarget(context, namespace, workloads, since, environment, valuesFile);
    }

    public boolean present() {
        return namespace != null;
    }

    /** The most that one triage looks at; more would bury the evidence that matters. */
    public static final int MAX_WORKLOADS = 6;

    /**
     * The workloads named, in order. Spaces separate them; commas too, except inside a label selector
     * ({@code app=a,tier=b} stays whole).
     */
    public List<String> workloads() {
        if (workload == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (String token : workload.trim().split("\\s+")) {
            if (token.contains("=")) {
                names.add(strip(token));
            } else {
                for (String part : token.split(",")) {
                    names.add(strip(part));
                }
            }
        }
        return names.stream().filter(name -> !name.isEmpty()).distinct().limit(MAX_WORKLOADS).toList();
    }

    /** A workload given as {@code key=value[,key=value]} rather than a name. */
    public static boolean isSelector(String workload) {
        return workload.contains("=");
    }

    private static String strip(String token) {
        return token.replaceAll("^,+|,+$", "");
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
