package com.triage.agent.bridge.ports.outbound;

import java.util.List;
import java.util.Map;

import com.triage.agent.bridge.domain.ToolDefinition;

import reactor.core.publisher.Mono;

/**
 * The tools the app offers to an agent. The app, not the agent, executes them, which is what
 * will keep cluster access read-only whichever agent is in use. Phase 0 ships a mock.
 */
public interface ToolbeltPort {

    List<ToolDefinition> tools();

    /** @return the tool's output as text for the model; errors when the tool is unknown */
    Mono<String> call(String name, Map<String, Object> input);
}
