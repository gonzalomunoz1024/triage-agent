package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * Exactly what is handed to the agent: the final prompt text and the tools on offer.
 *
 * @param maxToolRounds how many times the agent may come back for more tool calls
 */
public record AgentRun(String id, String prompt, String modelId, List<ToolDefinition> tools, int maxToolRounds) {
}
