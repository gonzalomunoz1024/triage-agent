package com.triage.agent.bridge.domain;

/**
 * Returned when a prompt is accepted; follow it at {@code /ws/prompts/{id}}.
 *
 * @param conversation the session this prompt belongs to; send it with the next prompt to carry on
 */
public record PromptAccepted(String id, String conversation) {
}
