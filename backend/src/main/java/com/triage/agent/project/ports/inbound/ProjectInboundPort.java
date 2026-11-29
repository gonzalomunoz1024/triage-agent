package com.triage.agent.project.ports.inbound;

import com.triage.agent.project.domain.Project;
import com.triage.agent.project.domain.ProjectDraft;
import com.triage.agent.project.domain.ProjectList;

import reactor.core.publisher.Mono;

/**
 * Saved projects: named bundles of repositories, clusters, skills and an agent to pick in the prompt
 * box at once. A draft that cannot be kept errors with IllegalArgumentException, in words for the
 * person; a name another project has already errors with a 409 ResponseStatusException; an id with
 * no project errors with {@link java.util.NoSuchElementException}.
 */
public interface ProjectInboundPort {

    /** Every project, sorted by name ignoring case, and where they are kept. */
    Mono<ProjectList> list();

    /** Keeps a new project under an id the app makes. */
    Mono<Project> create(ProjectDraft draft);

    /** Keeps the draft in place of the project, which keeps its id and when it was made. */
    Mono<Project> update(String id, ProjectDraft draft);

    /** Forgets the project. */
    Mono<Void> delete(String id);
}
