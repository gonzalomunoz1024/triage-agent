package com.triage.agent.devin.ports.outbound;

import java.nio.file.Path;

import com.triage.agent.devin.domain.RepoTarget;

import reactor.core.publisher.Mono;

/** Gets a repository's files onto this Mac with the user's own git credentials. */
public interface RepoSourcePort {

    /**
     * A shallow checkout of the repository's branch in a new folder under {@code workDir}, or the
     * user's local checkout when the target names one.
     */
    Mono<Path> checkout(RepoTarget repo, Path workDir);
}
