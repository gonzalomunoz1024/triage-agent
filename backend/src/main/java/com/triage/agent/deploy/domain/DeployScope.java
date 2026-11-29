package com.triage.agent.deploy.domain;

import java.util.List;

/**
 * Which workloads on a cluster belong to the repositories of a triage, worked out from their deploy
 * (CD) repositories. Logs are only collected from the pods of these workloads, so a busy namespace
 * shared with other teams does not leak into what an agent is sent.
 *
 * @param releases  one entry per release of a deploy repository that goes to the namespace asked about
 * @param deployRepos the deploy repositories that were looked at, in the workspace
 * @param notes     what the app could not work out, in sentences for the person; empty when all went well
 */
public record DeployScope(List<Release> releases, List<DeployRepo> deployRepos, List<String> notes) {

    public DeployScope {
        releases = releases == null ? List.of() : List.copyOf(releases);
        deployRepos = deployRepos == null ? List.of() : List.copyOf(deployRepos);
        notes = notes == null ? List.of() : List.copyOf(notes);
    }

    public static DeployScope empty(String note) {
        return new DeployScope(List.of(), List.of(), note == null ? List.of() : List.of(note));
    }

    /**
     * The workloads, as {@code kind/name} (for example {@code deployment/studio-bff}), in the order
     * found, each once.
     */
    public List<String> workloads() {
        return releases.stream().flatMap(release -> release.workloads().stream()).distinct().toList();
    }

    public boolean found() {
        return !workloads().isEmpty();
    }

    /**
     * One deploy repository in the workspace.
     *
     * @param name   its folder name in the workspace, for example {@code App-123-studio-cd}
     * @param path   the folder
     * @param origin where it was cloned from, without credentials; null when unknown
     * @param forRepo the code repository it was derived from; null when it was picked itself
     */
    public record DeployRepo(String name, String path, String origin, String forRepo) {
    }

    /**
     * One release of a deploy repository.
     *
     * @param repo       the deploy repository's folder name
     * @param valuesFile the release's values file, inside the repository
     * @param namespace  where it deploys
     * @param clusterUrl the cluster it deploys to, as the values file says; null when it does not say
     * @param workloads  {@code kind/name} of each workload the chart makes for this release
     * @param how        how the names were found, for the person: rendered with helm, or read from the chart
     */
    public record Release(String repo, String valuesFile, String namespace, String clusterUrl, List<String> workloads,
            String how) {

        public Release {
            workloads = workloads == null ? List.of() : List.copyOf(workloads);
        }
    }
}
