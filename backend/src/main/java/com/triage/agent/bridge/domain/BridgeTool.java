package com.triage.agent.bridge.domain;

import java.util.List;
import java.util.Map;

/**
 * A tool the connected VS Code window can run when the app asks it to.
 *
 * @param source {@code vscode} for a tool registered in VS Code (Copilot's own, or another
 *               extension's), {@code bridge} for one Triage Bridge runs itself
 */
public record BridgeTool(String name, String description, Map<String, Object> inputSchema, String source,
        List<String> tags) {

    public ToolDefinition definition() {
        return new ToolDefinition(name, description, inputSchema);
    }
}
