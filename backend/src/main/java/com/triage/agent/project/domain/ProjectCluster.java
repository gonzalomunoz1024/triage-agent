package com.triage.agent.project.domain;

/**
 * One cluster login a project picks.
 *
 * @param server  the cluster's API URL; null when not known
 * @param context the {@code oc} context to use
 * @param name    what the page calls the cluster
 */
public record ProjectCluster(String server, String context, String name) {
}
