package com.triage.agent.bridge.ports.inbound;

import java.util.List;

import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.Toolset;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface BridgeInboundPort {

    /** The connection to VS Code, and every agent with where it stands. */
    BridgeStatus status();

    /** Asks the agents for their state again, for example after the person signed in to one. */
    Mono<Void> refreshAgents();

    /** The toolsets a prompt can be sent with. */
    List<Toolset> toolsets();

    /** Starts the prompt straight away; the events are kept so a late subscriber misses nothing. */
    Mono<PromptAccepted> submit(PromptRequest request);

    /** Every event of the run from the beginning, ending after its Done or Error. */
    Flux<PromptEvent> events(String id);

    /** Stops a running prompt; a finished or unknown one is left alone. */
    Mono<Void> cancel(String id);

    /**
     * Answers the approval question for one tool call of a running prompt.
     * Errors with 404 when no such question is waiting.
     */
    Mono<Void> decide(String id, String callId, boolean approve);
}
