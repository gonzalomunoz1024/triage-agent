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
 * @param stageNote     one sentence about the current stage
 * @param liveStatus    the first line of Devin's newest message
 * @param seenEvents    ids of the newest Devin messages already added to the timeline
 * @param error         what went wrong, for the user, when the stage is {@code FAILED}
 * @param observations  what the app itself noticed in the cluster while gathering
 * @param requests      what this Mac was asked to run after the start, newest last
 * @param autoCollect   run the read-only oc commands Devin asks for inside the triage's own namespace and
 *                      cluster without asking
 * @param autoRun       run the other commands Devin asks for without asking, except the ones that always
 *                      wait for the user. False in a triage saved before there was such a switch
 * @param guard        why this triage always stops for review and always asks (it looks like production);
 *                      null when it does not
 * @param delivery      how the evidence reached Devin: {@link #ATTACHED}, {@link #INLINE}, or null before it
 *                      was sent
 * @param messagesAfter the cursor after the last full page of messages already read, so a long session is
 *                      not read from the start on every check
 * @param progress      Devin's plan and what it says it is doing now; null until it says
 * @param watch         when the app last checked the session and when it checks again; null before the
 *                      first check
 * @param unsent        evidence messages that did not reach Devin, as the names of the files in this
 *                      triage's folder that hold their text, in the order they go; empty when all arrived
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
        String error,
        List<String> observations,
        List<EvidenceRequest> requests,
        boolean autoCollect,
        boolean autoRun,
        String guard,
        String delivery,
        String messagesAfter,
        DevinProgress progress,
        Watch watch,
        List<String> unsent) {

    static final int MAX_TIMELINE = 500;
    public static final int MAX_REQUESTS = 30;
    public static final String ATTACHED = "attached";
    public static final String INLINE = "inline";

    public DevinTriage {
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        playbook = playbook == null ? PlaybookInfo.none() : playbook;
        seenEvents = seenEvents == null ? List.of() : List.copyOf(seenEvents);
        timeline = timeline == null ? List.of() : List.copyOf(timeline);
        observations = observations == null ? List.of() : List.copyOf(observations);
        requests = requests == null ? List.of() : List.copyOf(requests);
        unsent = unsent == null ? List.of() : List.copyOf(unsent);
    }

    public static DevinTriage start(String id, Instant now, DevinTriageRequest request) {
        return new DevinTriage(id, now, now, request, TriageStage.GATHERING, "Gathering evidence on this Mac",
                List.of(), List.of(), PlaybookInfo.none(), null, null, List.of(), List.of(), null, List.of(),
                List.of(), false, false, null, null, null, null, null, List.of());
    }

    public DevinTriage log(Instant at, String kind, String text) {
        return log(at, kind, text, List.of());
    }

    /** A line with the gathered files that went with it, by name. */
    public DevinTriage log(Instant at, String kind, String text, List<String> files) {
        List<TimelineEntry> next = new ArrayList<>(timeline);
        next.add(new TimelineEntry(at, kind, text, files));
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

    public DevinTriage addAttachment(Attachment attachment) {
        List<Attachment> next = new ArrayList<>(attachments);
        next.removeIf(existing -> existing.name().equals(attachment.name()));
        next.add(attachment);
        return withAttachments(next);
    }

    public boolean attached(String name) {
        return attachments.stream().anyMatch(attachment -> attachment.name().equals(name));
    }

    public DevinTriage addRequest(EvidenceRequest request) {
        List<EvidenceRequest> next = new ArrayList<>(requests);
        next.add(request);
        return withRequests(next);
    }

    public DevinTriage replaceRequest(EvidenceRequest request) {
        return withRequests(requests.stream().map(existing -> existing.id().equals(request.id()) ? request : existing)
                .toList());
    }

    public EvidenceRequest request(String requestId) {
        return requests.stream().filter(request -> request.id().equals(requestId)).findFirst().orElse(null);
    }

    /** Devin asked for something and the user has not answered yet. */
    public boolean hasPendingRequest() {
        return requests.stream().anyMatch(request -> request.status() == EvidenceRequest.Status.PENDING);
    }

    /**
     * Whether a request runs as soon as it arrives, because the user switched on running without
     * asking for every command in it that would run. One command that always asks, or one whose
     * switch is off, makes the whole request wait: a request is approved or declined as one. A triage
     * that looks like production never runs anything by itself.
     */
    public boolean runsWithoutAsking(EvidenceRequest request) {
        return guard == null && request.runnable()
                && request.commands().stream().filter(EvidenceRequest.Command::allowed).allMatch(this::switchedOn);
    }

    private boolean switchedOn(EvidenceRequest.Command command) {
        if (command.alwaysAsks()) {
            return false;
        }
        return EvidenceRequest.Command.OC.equals(command.kind()) ? autoCollect : autoRun;
    }

    public String sessionId() {
        return session == null ? null : session.sessionId();
    }

    /** How the session is followed so far; never null. */
    public Watch watching() {
        return watch == null ? Watch.NONE : watch;
    }
}
