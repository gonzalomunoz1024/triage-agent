package com.triage.agent.cluster.domain;

/**
 * One kubeconfig context: a cluster the user has logged in to at some point.
 *
 * @param login {@code ok}, {@code expired}, {@code unreachable}, or {@code unknown} when not checked
 * @param user  who the cluster says we are; only set when {@code login} is {@code ok}
 */
public record ClusterContext(String name, String server, String namespace, boolean current, String login,
        String user) {

    public static final String LOGIN_OK = "ok";
    public static final String LOGIN_EXPIRED = "expired";
    public static final String LOGIN_UNREACHABLE = "unreachable";
    public static final String LOGIN_UNKNOWN = "unknown";

    public ClusterContext withLogin(String login, String user) {
        return new ClusterContext(name, server, namespace, current, login, user);
    }
}
