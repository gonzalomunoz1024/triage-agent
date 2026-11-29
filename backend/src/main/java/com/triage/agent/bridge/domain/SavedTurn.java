package com.triage.agent.bridge.domain;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * One prompt of a session and everything the page was shown for it, as it is kept.
 *
 * @param id         the prompt's id, which is also the id its events are followed by while it runs
 * @param prompt     what the person typed
 * @param skills     the ids of the skills attached to it
 * @param images     the pictures attached to it, as files in the triage folder
 * @param agent      the id of the agent it went to
 * @param agentLabel that agent as it was named then
 * @param testMode   answered through the fake bridge, so it says nothing about the real agent
 * @param events     what the page was shown, in order; consecutive pieces of text are joined
 * @param times      when each of {@code events} happened, in milliseconds since 1970, in the same order; for
 *                   joined text, when its last piece came. Empty for a session kept before times were
 */
public record SavedTurn(String id, String prompt, List<String> skills, List<SavedImage> images, String agent,
        String agentLabel, String modelId, boolean structured, boolean autoRun, boolean testMode, Instant started,
        List<PromptEvent> events, List<Long> times) {

    public static final String INTERRUPTED_CODE = "interrupted";
    public static final String CANCELLED_CODE = "cancelled";

    public SavedTurn(String id, String prompt, List<String> skills, String agent, String agentLabel, String modelId,
            boolean structured, boolean autoRun, boolean testMode, Instant started, List<PromptEvent> events,
            List<Long> times) {
        this(id, prompt, skills, List.of(), agent, agentLabel, modelId, structured, autoRun, testMode, started, events,
                times);
    }

    public SavedTurn {
        skills = skills == null ? List.of() : List.copyOf(skills);
        // a session kept before pictures could be attached has none
        images = images == null ? List.of() : List.copyOf(images);
        events = events == null ? List.of() : List.copyOf(events);
        // times that do not line up with the events say nothing
        times = times == null || times.size() != events.size() ? List.of() : List.copyOf(times);
    }

    /** Whether its answer ended, one way or another. */
    @JsonIgnore
    public boolean ended() {
        return !events.isEmpty() && PromptEvent.isTerminal(events.get(events.size() - 1));
    }

    /** Where this prompt stands, as one of the states of {@link SessionSummary}. */
    @JsonIgnore
    public String state() {
        PromptEvent last = events.isEmpty() ? null : events.get(events.size() - 1);
        if (last instanceof PromptEvent.Done) {
            return events.stream().anyMatch(PromptEvent.Reported.class::isInstance) ? SessionSummary.FINDINGS
                    : SessionSummary.ANSWERED;
        }
        if (last instanceof PromptEvent.Error error) {
            return switch (error.code() == null ? "" : error.code()) {
                case CANCELLED_CODE -> SessionSummary.STOPPED;
                case INTERRUPTED_CODE -> SessionSummary.INTERRUPTED;
                default -> SessionSummary.FAILED;
            };
        }
        return waitsForThePerson() ? SessionSummary.WAITING : SessionSummary.WORKING;
    }

    private boolean waitsForThePerson() {
        Set<String> open = new HashSet<>();
        for (PromptEvent event : events) {
            if (event instanceof PromptEvent.ApprovalRequested asked) {
                open.add("approval:" + asked.callId());
            } else if (event instanceof PromptEvent.ApprovalResolved resolved) {
                open.remove("approval:" + resolved.callId());
            } else if (event instanceof PromptEvent.Question question) {
                open.add("question:" + question.callId());
            } else if (event instanceof PromptEvent.Answered answered) {
                open.remove("question:" + answered.callId());
            }
        }
        return !open.isEmpty();
    }

    /** The same prompt with other events, and when each of them happened. */
    public SavedTurn withEvents(List<PromptEvent> others, List<Long> when) {
        return new SavedTurn(id, prompt, skills, images, agent, agentLabel, modelId, structured, autoRun, testMode,
                started, others, when);
    }

    /** The same prompt with none of its events. */
    public SavedTurn withoutEvents() {
        return withEvents(List.of(), List.of());
    }
}
