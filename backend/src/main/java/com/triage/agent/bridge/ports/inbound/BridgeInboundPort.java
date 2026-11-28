package com.triage.agent.bridge.ports.inbound;

import java.util.List;

import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.ToolDefinition;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

public interface BridgeInboundPort {

    BridgeStatus status();

    /** Tools the model is offered when a prompt asks for them. */
    List<ToolDefinition> tools();

    /** Starts the prompt straight away; the events are kept so a late subscriber misses nothing. */
    Mono<PromptAccepted> submit(PromptRequest request);

    /** Every event of the run from the beginning, ending after its Done or Error. */
    Flux<PromptEvent> events(String id);

    /** Stops a running prompt; a finished or unknown one is left alone. */
    Mono<Void> cancel(String id);
}
