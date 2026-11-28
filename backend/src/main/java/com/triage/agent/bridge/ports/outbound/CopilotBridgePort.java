package com.triage.agent.bridge.ports.outbound;

import java.util.Map;
import java.util.function.BiFunction;

import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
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

    /**
     * Runs one prompt. Emits chunks and tool activity, then exactly one Done or Error, then
     * completes. Cancelling the subscription cancels the request in VS Code.
     *
     * @param toolExecutor called with (tool name, input) whenever the model asks for a tool
     */
    Flux<PromptEvent> run(AgentRun run, BiFunction<String, Map<String, Object>, Mono<ToolOutput>> toolExecutor);
}
