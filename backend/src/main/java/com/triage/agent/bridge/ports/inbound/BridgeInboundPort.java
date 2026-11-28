package com.triage.agent.bridge.ports.inbound;

import java.util.List;

import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.SessionDetail;
import com.triage.agent.bridge.domain.SessionList;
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

    /**
     * Starts the prompt straight away; the events are kept so a late subscriber misses nothing.
     * A prompt that names a session carries on with everything said in it so far, also after the
     * app was restarted. Errors with 404 when that session is no longer kept, and with 409 while
     * it is still answering.
     */
    Mono<PromptAccepted> submit(PromptRequest request);

    /** The sessions that are kept, newest first, each as one line. */
    Mono<SessionList> sessions();

    /**
     * One session with everything the page was shown in it. Errors with 404 when it is not kept.
     */
    Mono<SessionDetail> session(String id);

    /**
     * Deletes a session for good. Errors with 404 when it is not kept, and with 409 while it is
     * answering.
     */
    Mono<Void> forget(String id);

    /** Every event of the run from the beginning, ending after its Done or Error. */
    Flux<PromptEvent> events(String id);

    /** Stops a running prompt; a finished or unknown one is left alone. */
    Mono<Void> cancel(String id);

    /**
     * Answers the approval question for one tool call of a running prompt.
     * Errors with 404 when no such question is waiting.
     */
    Mono<Void> decide(String id, String callId, boolean approve);

    /**
     * Answers a question the model asked the person in a running prompt.
     * Errors with 404 when no such question is waiting.
     */
    Mono<Void> answer(String id, String callId, String answer);
}
