package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * Exactly what is handed to the agent: what to say to it now, what was said before, and the tools
 * on offer.
 *
 * @param agent         id of the agent that runs it, see {@link AgentInfo#id()}
 * @param prompt        the new message for the model
 * @param maxToolRounds how many times the agent may come back for more tool calls
 * @param history       the conversation before {@code prompt}, oldest first, for an agent that
 *                      takes one ({@link AgentInfo#history()}); otherwise empty
 * @param session       the agent's own id of the conversation to continue, from an earlier
 *                      {@link PromptEvent.Done#session()}, or null
 * @param images        the pictures that go with {@code prompt}, for the agent to show its model
 */
public record AgentRun(String id, String agent, String prompt, String modelId, List<ToolDefinition> tools,
        int maxToolRounds, List<Message> history, String session, List<ImageRef> images) {

    public AgentRun {
        tools = tools == null ? List.of() : List.copyOf(tools);
        history = history == null ? List.of() : List.copyOf(history);
        images = images == null ? List.of() : List.copyOf(images);
    }

    public AgentRun(String id, String agent, String prompt, String modelId, List<ToolDefinition> tools,
            int maxToolRounds, List<Message> history, String session) {
        this(id, agent, prompt, modelId, tools, maxToolRounds, history, session, List.of());
    }

    /** The same run, with these pictures for the model to look at. */
    public AgentRun withImages(List<ImageRef> images) {
        return new AgentRun(id, agent, prompt, modelId, tools, maxToolRounds, history, session, images);
    }

    public AgentRun(String id, String agent, String prompt, String modelId, List<ToolDefinition> tools,
            int maxToolRounds) {
        this(id, agent, prompt, modelId, tools, maxToolRounds, List.of(), null);
    }
}
