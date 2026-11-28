package com.triage.agent.cluster.ports.inbound;

import java.util.List;

import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.OcOutcome;

import reactor.core.publisher.Mono;

public interface ClusterInboundPort {

    /**
     * Whether {@code oc} is installed and which clusters the user has contexts for.
     *
     * @param checkLogins also ask each cluster whether the login still works (slower)
     */
    Mono<ClusterStatus> status(boolean checkLogins);

    /**
     * Runs one command on behalf of an agent if the read-only policy allows it. Never errors:
     * a refusal, a failure and a timeout all come back as an outcome the agent can read.
     */
    Mono<OcOutcome> runReadOnly(List<String> args);

    /**
     * The same, keeping up to {@code maxOutputChars} of output instead of the agent default. Used when
     * the app gathers evidence itself (for example to send to Devin), where longer logs help.
     */
    default Mono<OcOutcome> runReadOnly(List<String> args, int maxOutputChars) {
        return runReadOnly(args);
    }
}
