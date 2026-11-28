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
        @JsonSubTypes.Type(value = PromptEvent.ApprovalRequested.class, name = "approval_requested"),
        @JsonSubTypes.Type(value = PromptEvent.ApprovalResolved.class, name = "approval_resolved"),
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
     * @param outcome {@code ok}, {@code failed}, {@code blocked} or {@code denied}, see {@link ToolOutput}
     */
    record ToolResult(String callId, String name, String output, String outcome) implements PromptEvent {
    }

    /**
     * The tool call {@code callId} waits for the person to approve or deny it.
     *
     * @param level  {@link ToolRisk#ASK} or {@link ToolRisk#ALWAYS_ASK}
     * @param reason why it needs approval, in one sentence
     */
    record ApprovalRequested(String callId, String level, String reason) implements PromptEvent {
    }

    /**
     * The approval question for {@code callId} is settled.
     *
     * @param by {@link #BY_PERSON}, {@link #BY_AUTO_RUN}, {@link #BY_TIMEOUT} or {@link #BY_CANCEL}
     */
    record ApprovalResolved(String callId, boolean approved, String by) implements PromptEvent {
        public static final String BY_PERSON = "you";
        public static final String BY_AUTO_RUN = "auto_run";
        public static final String BY_TIMEOUT = "timeout";
        public static final String BY_CANCEL = "cancel";
    }

    /**
     * Never leaves the app: tells the idle timer that a run is waiting on a tool or on the
     * person, not hanging.
     */
    record KeepAlive() implements PromptEvent {
    }

    /** The structured answer was valid. */
    record Parsed(String diagnosis, int confidence) implements PromptEvent {
    }

    /** A structured answer was requested but the reply did not match the contract. */
    record ParseError(String message) implements PromptEvent {
    }

    /**
     * @param durationMs filled in by the use case, not the agent
     * @param session    the agent's own id for the conversation, when the person can go back to it
     *                   there; otherwise null
     */
    record Done(String model, int toolRounds, Long durationMs, String session) implements PromptEvent {

        public Done(String model, int toolRounds, Long durationMs) {
            this(model, toolRounds, durationMs, null);
        }
    }

    record Error(String code, String message) implements PromptEvent {
    }

    static boolean isTerminal(PromptEvent event) {
        return event instanceof Done || event instanceof Error;
    }
}
