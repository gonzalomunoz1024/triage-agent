package com.triage.agent.cluster.ports.outbound;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import com.triage.agent.cluster.domain.OcResult;

import reactor.core.publisher.Mono;

/** The {@code oc} program on this machine. It does no checking: callers decide what may run. */
public interface OcCliPort {

    /** Where {@code oc} was found, or empty when it is not installed. */
    Optional<String> binary();

    /**
     * Runs {@code oc} with these arguments, without a shell, using the user's own kubeconfig.
     * Errors only when the program cannot be started at all.
     */
    Mono<OcResult> run(List<String> args, Duration timeout);
}
