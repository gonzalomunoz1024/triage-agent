package com.triage.agent.bridge.domain;

import java.util.Map;

/** A tool the model may call. {@code inputSchema} is a JSON Schema object. */
public record ToolDefinition(String name, String description, Map<String, Object> inputSchema) {
}
