package com.triage.agent.cluster.ports.inbound;

import java.util.List;

import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.LoginResult;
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

    /**
     * The same, for a command the app repeats by itself, such as a watch that looks at a namespace
     * every few seconds. It is checked and redacted like any other; it is written to the app log only
     * when it is refused or fails, so the log is not filled with the same lines.
     */
    default Mono<OcOutcome> runQuietly(List<String> args, int maxOutputChars) {
        return runReadOnly(args, maxOutputChars);
    }

    /**
     * Signs the user in to a cluster with {@code oc login}, on their say-so. Given an API URL the
     * sign-in happens in their browser; given the line from the web console's "Copy login command"
     * that line is run. The app keeps nothing: {@code oc} stores the login in the kubeconfig, as it
     * does when the user types the command in Terminal.
     *
     * @param input an API URL, or a whole {@code oc login …} line
     * @return how it went; errors with IllegalArgumentException when the input is neither, and
     *         IllegalStateException when another sign-in is still going on
     */
    Mono<LoginResult> login(String input);
}
