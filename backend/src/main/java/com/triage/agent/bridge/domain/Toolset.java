package com.triage.agent.bridge.domain;

import java.util.List;

/** A named group of tools a prompt can be sent with, as listed for the UI. */
public record Toolset(String id, String label, String description, List<ToolDefinition> tools) {
}
