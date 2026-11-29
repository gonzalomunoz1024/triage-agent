package com.triage.agent.project.domain;

import java.util.List;

/**
 * Every saved project.
 *
 * @param projects sorted by name, ignoring case
 * @param place    where they are kept, in words for the person
 */
public record ProjectList(List<Project> projects, String place) {

    public ProjectList {
        projects = projects == null ? List.of() : List.copyOf(projects);
    }
}
