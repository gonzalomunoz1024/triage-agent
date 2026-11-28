package com.triage.agent.bridge.ports.outbound;

import java.util.List;
import java.util.Map;

import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.ToolOutput;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * A place AI agents live, and the one seam between the app and an agent. What a prompt goes
 * through on its way (the tools on offer, the approval rules, auto-run, the structured answer, the
 * replayable stream) is the same for every agent and lives in the use case, so an agent only has
 * to take a prompt and report back in {@link PromptEvent}s.
 *
 * <p>Today there is one implementation: the Triage Bridge extension in VS Code, which brings
 * GitHub Copilot and Claude. It reports its agents itself, so one more agent in the extension
 * needs no change on this side.
 */
public interface AgentPort {

    /** The agents reached through this port and where each stands right now. Never empty, never throws. */
    List<AgentInfo> agents();

    /** Asks for a fresh look at the agents, for example after the person signed in. Returns at once. */
    default void refreshAgents() {
    }

    /**
     * Runs one prompt with the agent {@link AgentRun#agent()}. Emits chunks and tool activity, then
     * exactly one Done or Error, then completes. Cancelling the subscription cancels the request.
     *
     * @param toolExecutor called whenever the model asks for a tool; the agent never runs one itself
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

        /** Runs one of {@link BridgePort#tools()} in the VS Code window that is handling this prompt. */
        Mono<ToolOutput> invokeRemote(String name, Map<String, Object> input);
    }
}
