package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * A named group of tools a prompt can be sent with, as listed for the UI.
 *
 * @param approvals true when some calls wait for the person's approval, so auto-run applies
 * @param choices   the tools the person can pick from, or null when the set is fixed
 */
public record Toolset(String id, String label, String description, List<ToolDefinition> tools, boolean approvals,
        List<ToolChoice> choices) {

    public static Toolset fixed(String id, String label, String description, List<ToolDefinition> tools) {
        return new Toolset(id, label, description, tools, false, null);
    }
}
