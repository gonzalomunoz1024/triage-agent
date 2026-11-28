package com.triage.agent.workspace.ports.outbound;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import com.triage.agent.shared.ProcessRunner;

import reactor.core.publisher.Mono;

/** The {@code git} program on this machine. It does no checking: callers decide what may run. */
public interface GitCliPort {

    /** Where {@code git} was found, or empty when it is not installed. */
    Optional<String> binary();

    /**
     * Runs {@code git} with these arguments, without a shell, using the person's own git logins.
     * It can never stop to ask a question. Errors only when the program cannot be started at all.
     *
     * @param directory the folder to run in, or null when it does not matter
     */
    Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout);
}
