package com.triage.agent.bridge.ports.outbound;

import java.util.List;
import java.util.Map;

import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.ToolRisk;

import reactor.core.publisher.Mono;

/**
 * A set of tools the app offers to an agent. The app, not the agent, executes them, which is what
 * keeps cluster access read-only whichever agent is in use.
 */
public interface ToolbeltPort {

    /** Stable id the UI sends with a prompt, for example {@code oc}. */
    String id();

    /** Short name shown in the UI. */
    String label();

    /** One sentence for the UI on what the model can do with these tools. */
    String description();

    List<ToolDefinition> tools();

    /** Guidance placed before the person's prompt; may look at the current state of the machine. */
    default Mono<String> instructions() {
        return Mono.just("You can call these tools to gather evidence before you answer: "
                + String.join(", ", tools().stream().map(ToolDefinition::name).toList())
                + ". Call one when its output would help.");
    }

    /**
     * Whether these tools are part of the {@code all} toolset, which is what a prompt is normally
     * sent with. A toolbelt that only exists to demonstrate something says no.
     */
    default boolean inAll() {
        return true;
    }

    /** How many times the agent may come back for more tool calls in one run. */
    default int maxToolRounds() {
        return 8;
    }

    /** Whether this call must wait for the person's approval. Tools that only read need none. */
    default ToolRisk risk(String name, Map<String, Object> input) {
        return ToolRisk.none();
    }

    /** @return the tool's output for the model; errors when the tool is unknown */
    Mono<ToolOutput> call(String name, Map<String, Object> input);
}
