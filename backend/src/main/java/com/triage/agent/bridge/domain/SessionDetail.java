package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * A session as the page opens it.
 *
 * @param turns      each prompt with what was shown for it, oldest first
 * @param activeTurn the id of the prompt that is being answered now, or null. Its events are left
 *                   out of {@code turns}: they are followed from the start under this id instead
 */
public record SessionDetail(SessionSummary summary, List<SavedTurn> turns, String activeTurn) {
}
