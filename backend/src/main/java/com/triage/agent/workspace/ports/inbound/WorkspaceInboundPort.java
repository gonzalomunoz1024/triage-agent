package com.triage.agent.workspace.ports.inbound;

import java.nio.file.Path;

import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;

import reactor.core.publisher.Mono;

/** The folder where the app keeps the repositories it works on, one folder per repository. */
public interface WorkspaceInboundPort {

    /** The workspace folder, created when it does not exist yet. */
    Path directory();

    /** The folder and every repository in it. */
    Mono<WorkspaceStatus> status();

    /**
     * What {@link #use} would do for this reference, worked out from the disk alone.
     *
     * @throws IllegalArgumentException when the reference cannot be understood
     */
    RepoPlan plan(String reference);

    /**
     * Makes a repository available: reuses its folder when it is already in the workspace, clones
     * it when it is not.
     *
     * @param reference a clone URL, {@code owner/name}, or the name of a repository already here
     * @param branch    a branch to switch to, or null to leave the branch alone
     * @param update    also fast-forward the branch to its remote
     * @return errors with IllegalArgumentException for a reference that cannot be used, and with
     *         IllegalStateException when git could not do it
     */
    Mono<RepoResult> use(String reference, String branch, boolean update);
}
