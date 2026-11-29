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
 * @param repos        folder names of the workspace repositories picked for the session; null keeps
 *                     what the session already has
 * @param clusters     context names of the clusters picked for the session; null keeps what the
 *                     session already has
 * @param skills       ids of the skills attached to this one message
 * @param images       pictures attached to this one message; null for none
 */
public record PromptRequest(String prompt, String modelId, boolean structured, String toolset, boolean autoRun,
        List<String> tools, String agent, String conversation, List<String> repos, List<String> clusters,
        List<String> skills, List<ImageUpload> images) {

    public PromptRequest(String prompt, String modelId, boolean structured, String toolset, boolean autoRun,
            List<String> tools, String agent, String conversation, List<String> repos, List<String> clusters,
            List<String> skills) {
        this(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation, repos, clusters, skills, null);
    }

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

    public PromptRequest(String prompt, String modelId, boolean structured, String toolset, boolean autoRun,
            List<String> tools, String agent, String conversation) {
        this(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation, null, null, null);
    }

    /** The same prompt, for another agent. */
    public PromptRequest withAgent(String agent) {
        return new PromptRequest(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation, repos,
                clusters, skills, images);
    }

    /** The same prompt, as the next message of a session. */
    public PromptRequest in(String conversation) {
        return new PromptRequest(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation, repos,
                clusters, skills, images);
    }

    /** The same prompt, with these repositories and clusters picked for its session. */
    public PromptRequest picking(List<String> repos, List<String> clusters) {
        return new PromptRequest(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation, repos,
                clusters, skills, images);
    }

    /** The same prompt, with these skills attached to it. */
    public PromptRequest withSkills(List<String> skills) {
        return new PromptRequest(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation, repos,
                clusters, skills, images);
    }

    /** The same prompt, with these pictures attached to it. */
    public PromptRequest withImages(List<ImageUpload> images) {
        return new PromptRequest(prompt, modelId, structured, toolset, autoRun, tools, agent, conversation, repos,
                clusters, skills, images);
    }
}
