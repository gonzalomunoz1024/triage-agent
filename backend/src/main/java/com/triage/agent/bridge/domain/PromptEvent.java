package com.triage.agent.bridge.domain;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/**
 * One step of a prompt's life, streamed to the UI as JSON with a {@code type} field.
 * Every run ends with exactly one {@link Done} or {@link Error}.
 */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type")
@JsonSubTypes({
        @JsonSubTypes.Type(value = PromptEvent.Chunk.class, name = "chunk"),
        @JsonSubTypes.Type(value = PromptEvent.ToolCall.class, name = "tool_call"),
        @JsonSubTypes.Type(value = PromptEvent.ToolResult.class, name = "tool_result"),
        @JsonSubTypes.Type(value = PromptEvent.Parsed.class, name = "parsed"),
        @JsonSubTypes.Type(value = PromptEvent.ParseError.class, name = "parse_error"),
        @JsonSubTypes.Type(value = PromptEvent.Done.class, name = "done"),
        @JsonSubTypes.Type(value = PromptEvent.Error.class, name = "error"),
})
public sealed interface PromptEvent {

    /** A piece of the answer text, in order. */
    record Chunk(String text) implements PromptEvent {
    }

    /** The model asked for a tool. {@code callId} ties it to its {@link ToolResult}. */
    record ToolCall(String callId, String name, Map<String, Object> input) implements PromptEvent {
    }

    /**
     * What the tool returned to the model.
     *
     * @param outcome {@code ok}, {@code failed} or {@code blocked}, see {@link ToolOutput}
     */
    record ToolResult(String callId, String name, String output, String outcome) implements PromptEvent {
    }

    /** The structured answer was valid. */
    record Parsed(String diagnosis, int confidence) implements PromptEvent {
    }

    /** A structured answer was requested but the reply did not match the contract. */
    record ParseError(String message) implements PromptEvent {
    }

    /** {@code durationMs} is filled in by the use case, not the agent. */
    record Done(String model, int toolRounds, Long durationMs) implements PromptEvent {
    }

    record Error(String code, String message) implements PromptEvent {
    }

    static boolean isTerminal(PromptEvent event) {
        return event instanceof Done || event instanceof Error;
    }
}
