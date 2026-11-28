package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * One message from the person: the start of a session, or the next thing they say in one.
 *
 * @param modelId      exact model id to use, or null to let the agent choose
 * @param structured   ask for the JSON answer contract and parse it
 * @param toolset      id of the toolset the model may call: {@code all} for every tool, another id for
 *                     one group, or null or blank for none
 * @param autoRun      approve tool calls without asking, except the ones that always ask
 * @param tools        names of the tools to offer from a toolset with choices, or null for its defaults
 *                     (for {@code all}: everything)
 * @param agent        id of the agent to send it to, see {@link AgentInfo#id()}; null or blank for the
 *                     first one listed
 * @param conversation the session to carry on, from {@link PromptAccepted#conversation()}; null or
 *                     blank starts a new one
 */
public record PromptRequest(String prompt, String modelId, boolean structured, String toolset, boolean autoRun,
        List<String> tools, String agent, String conversation) {

    public PromptRequest(String prompt, String modelId, boolean structured, String toolset) {
        this(prompt, modelId, structured, toolset, false, null, null, null);
    }

    public PromptRequest(String prompt, String modelId, boolean structured, String toolset, boolean autoRun,
            List<String> tools) {
        this(prompt, modelId, structured, toolset, autoRun, tools, null, null);
    }

    public PromptRequest(String prompt, String modelId, boolean structured, String toolset, boolean autoRun,
            List<String> tools, String agent) {
        this(prompt, modelId, structured, toolset, autoRun, tools, agent, null);
    }

    /** The same prompt, for another agent. */
    public PromptRequest withAgent(String agent) {
        return new PromptRequest(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation);
    }

    /** The same prompt, as the next message of a session. */
    public PromptRequest in(String conversation) {
        return new PromptRequest(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation);
    }
}
