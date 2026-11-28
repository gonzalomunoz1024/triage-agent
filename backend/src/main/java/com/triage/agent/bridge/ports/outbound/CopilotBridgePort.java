package com.triage.agent.bridge.ports.outbound;

import java.util.List;
import java.util.Map;

import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.BridgeTool;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.ToolOutput;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * GitHub Copilot, reached through the Triage Bridge extension running in VS Code.
 * This is the seed of the general agent port: Claude and Devin adapters will share its shape.
 */
public interface CopilotBridgePort {

    BridgeStatus status();

    /** The tools the connected VS Code window can run for the app; empty when none is connected. */
    List<BridgeTool> tools();

    /**
     * Runs one prompt. Emits chunks and tool activity, then exactly one Done or Error, then
     * completes. Cancelling the subscription cancels the request in VS Code.
     *
     * @param toolExecutor called whenever the model asks for a tool
     */
    Flux<PromptEvent> run(AgentRun run, ToolExecutor toolExecutor);

    /** Decides what a tool call returns to the model. */
    @FunctionalInterface
    interface ToolExecutor {
        Mono<ToolOutput> execute(String callId, String name, Map<String, Object> input, ToolContext context);
    }

    /** What a tool call can do besides returning its output. */
    interface ToolContext {

        /** Adds an event to the run's stream, in order with the agent's own events. */
        void emit(PromptEvent event);

        /** Runs one of {@link #tools()} in the VS Code window that is handling this prompt. */
        Mono<ToolOutput> invokeRemote(String name, Map<String, Object> input);
    }
}
