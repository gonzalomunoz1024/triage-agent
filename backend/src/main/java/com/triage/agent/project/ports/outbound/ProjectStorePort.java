package com.triage.agent.project.ports.outbound;

import java.util.List;
import java.util.Optional;

import com.triage.agent.project.domain.Project;

/**
 * Where projects are kept between starts of the app. For now that is one file per project in the
 * app's home folder; the plan is for projects to move to MongoDB, and then an adapter for it takes
 * the place of the files behind this same port, with nothing above it changing. Every call may
 * block on the disk or the network, so none of them belongs on a thread that serves requests.
 */
public interface ProjectStorePort {

    /** Keeps the project, in place of what was kept under its id before. */
    void save(Project project);

    /** The project, or empty when none is kept under that id or it can no longer be read. */
    Optional<Project> load(String id);

    /** Every project that is kept and can be read, in no particular order. */
    List<Project> list();

    /** @return false when nothing was kept under that id */
    boolean delete(String id);

    /** Where they are kept, in words for the person. */
    String place();
}
