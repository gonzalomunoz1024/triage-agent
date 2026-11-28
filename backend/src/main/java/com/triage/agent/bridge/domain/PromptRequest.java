package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * One prompt from the UI.
 *
 * @param modelId    exact model id to use, or null to let the agent choose
 * @param structured ask for the JSON answer contract and parse it
 * @param toolset    id of the toolset the model may call: {@code all} for every tool, another id for
 *                   one group, or null or blank for none
 * @param autoRun    approve tool calls without asking, except the ones that always ask
 * @param tools      names of the tools to offer from a toolset with choices, or null for its defaults
 *                   (for {@code all}: everything)
 * @param agent      id of the agent to send it to, see {@link AgentInfo#id()}; null or blank for the
 *                   first one listed
 */
public record PromptRequest(String prompt, String modelId, boolean structured, String toolset, boolean autoRun,
        List<String> tools, String agent) {

    public PromptRequest(String prompt, String modelId, boolean structured, String toolset) {
        this(prompt, modelId, structured, toolset, false, null, null);
    }

    public PromptRequest(String prompt, String modelId, boolean structured, String toolset, boolean autoRun,
            List<String> tools) {
        this(prompt, modelId, structured, toolset, autoRun, tools, null);
    }

    /** The same prompt, for another agent. */
    public PromptRequest withAgent(String agent) {
        return new PromptRequest(prompt, modelId, structured, toolset, autoRun, tools, agent);
    }
}
