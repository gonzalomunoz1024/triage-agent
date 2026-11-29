package com.triage.agent.project.domain;

import java.time.Instant;
import java.util.List;

/**
 * A saved bundle of what the person picks in the prompt box, so ten repositories are picked once
 * and not every session. It is a {@link ProjectDraft} that has been checked and kept.
 *
 * @param id        made by the app
 * @param agent     the agent to answer with; null for the one the page would pick anyway
 * @param createdAt when it was first saved
 * @param updatedAt when it was saved last
 */
public record Project(String id, String name, List<ProjectRepo> repos, List<ProjectCluster> clusters, List<String> skills,
        String agent, Instant createdAt, Instant updatedAt) {

    public Project {
        repos = repos == null ? List.of() : List.copyOf(repos);
        clusters = clusters == null ? List.of() : List.copyOf(clusters);
        skills = skills == null ? List.of() : List.copyOf(skills);
    }

    /** A project made from a checked draft. */
    public static Project of(String id, ProjectDraft draft, Instant createdAt, Instant updatedAt) {
        return new Project(id, draft.name(), draft.repos(), draft.clusters(), draft.skills(), draft.agent(), createdAt,
                updatedAt);
    }
}
