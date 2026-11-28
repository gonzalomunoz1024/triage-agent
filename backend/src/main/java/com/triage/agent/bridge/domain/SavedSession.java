package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * A session as it is kept between starts of the app. The summary comes first, so the list of
 * sessions can be read without reading what was said in each.
 *
 * @param version      the layout of this record, for a later version of the app that changes it
 * @param sessionAgent the id of the agent that answered last
 * @param agentSession that agent's own id for the conversation, when it keeps one
 * @param transcript   what the model has been told and has said, in the shape a model reads it
 * @param turns        what the page shows: each prompt with its events, oldest first
 */
public record SavedSession(int version, SessionSummary summary, String sessionAgent, String agentSession,
        List<Message> transcript, List<SavedTurn> turns) {

    public static final int VERSION = 1;

    public SavedSession {
        transcript = transcript == null ? List.of() : List.copyOf(transcript);
        turns = turns == null ? List.of() : List.copyOf(turns);
    }
}
