package com.triage.agent.bridge.domain;

/** Returned when a prompt is accepted; follow it at {@code /ws/prompts/{id}}. */
public record PromptAccepted(String id) {
}
