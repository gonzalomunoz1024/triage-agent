package com.triage.agent.bridge.domain;

import java.util.List;

/** Exactly what is handed to the agent: the final prompt text and the tools on offer. */
public record AgentRun(String id, String prompt, String modelId, List<ToolDefinition> tools) {
}
