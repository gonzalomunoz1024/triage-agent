package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * Returned when a prompt is accepted; follow it at {@code /ws/prompts/{id}}.
 *
 * @param conversation the session this prompt belongs to; send it with the next prompt to carry on
 * @param images       the pictures that came with it, as they were saved, in the order they came
 */
public record PromptAccepted(String id, String conversation, List<SavedImage> images) {

    public PromptAccepted {
        images = images == null ? List.of() : List.copyOf(images);
    }

    public PromptAccepted(String id, String conversation) {
        this(id, conversation, List.of());
    }
}
