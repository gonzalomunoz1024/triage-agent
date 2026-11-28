package com.triage.agent.devin.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import lombok.With;

/**
 * One triage run with Devin: what was asked, what the app gathered and sent, and what Devin is
 * doing. It is saved as JSON under {@code ~/.triage-agent/devin/triages/} after every change, so the
 * app can be closed and reopened while Devin works.
 *
 * @param stageNote   one sentence about the current stage
 * @param liveStatus  the first line of Devin's newest message
 * @param seenEvents  ids of Devin messages already added to the timeline
 * @param error       what went wrong, for the user, when the stage is {@code FAILED}
 */
@With
public record DevinTriage(
        String id,
        Instant createdAt,
        Instant updatedAt,
        DevinTriageRequest request,
        TriageStage stage,
        String stageNote,
        List<EvidenceItem> evidence,
        List<Attachment> attachments,
        PlaybookInfo playbook,
        DevinSession session,
        String liveStatus,
        List<String> seenEvents,
        List<TimelineEntry> timeline,
        String error) {

    static final int MAX_TIMELINE = 500;

    public DevinTriage {
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        playbook = playbook == null ? PlaybookInfo.none() : playbook;
        seenEvents = seenEvents == null ? List.of() : List.copyOf(seenEvents);
        timeline = timeline == null ? List.of() : List.copyOf(timeline);
    }

    public static DevinTriage start(String id, Instant now, DevinTriageRequest request) {
        return new DevinTriage(id, now, now, request, TriageStage.GATHERING, "Gathering evidence on this Mac",
                List.of(), List.of(), PlaybookInfo.none(), null, null, List.of(), List.of(), null);
    }

    public DevinTriage log(Instant at, String kind, String text) {
        List<TimelineEntry> next = new ArrayList<>(timeline);
        next.add(new TimelineEntry(at, kind, text));
        if (next.size() > MAX_TIMELINE) {
            next = next.subList(next.size() - MAX_TIMELINE, next.size());
        }
        return withTimeline(next).withUpdatedAt(at);
    }

    public DevinTriage moveTo(Instant at, TriageStage next, String note) {
        return withStage(next).withStageNote(note).withUpdatedAt(at);
    }

    public DevinTriage fail(Instant at, String message) {
        return withStage(TriageStage.FAILED).withStageNote("Stopped").withError(message).log(at, TimelineEntry.ERROR,
                message);
    }

    public DevinTriage addEvidence(EvidenceItem item) {
        List<EvidenceItem> next = new ArrayList<>(evidence);
        next.removeIf(existing -> existing.name().equals(item.name()));
        next.add(item);
        return withEvidence(next);
    }

    public DevinTriage markSeen(List<String> eventIds) {
        List<String> next = new ArrayList<>(seenEvents);
        next.addAll(eventIds);
        if (next.size() > MAX_TIMELINE) {
            next = next.subList(next.size() - MAX_TIMELINE, next.size());
        }
        return withSeenEvents(next);
    }

    public String sessionId() {
        return session == null ? null : session.sessionId();
    }
}
