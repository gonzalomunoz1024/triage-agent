package com.triage.agent.devin.domain;

/**
 * Where on OpenShift the problem shows. Everything is optional: with no namespace the app collects
 * no cluster evidence at all.
 *
 * @param context   the oc context (cluster login) to use; null for the current one
 * @param namespace the namespace (project)
 * @param workload  a deployment name, or a label selector such as {@code app=checkout}; null for the
 *                  whole namespace, where unhealthy pods are picked
 * @param since     how far back logs go, for example {@code 1h}; null for the last lines only
 */
public record ClusterTarget(String context, String namespace, String workload, String since) {

    public ClusterTarget {
        context = blankToNull(context);
        namespace = blankToNull(namespace);
        workload = blankToNull(workload);
        since = blankToNull(since);
    }

    public boolean present() {
        return namespace != null;
    }

    /** A workload given as {@code key=value[,key=value]} rather than a deployment name. */
    public boolean workloadIsSelector() {
        return workload != null && workload.contains("=");
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
