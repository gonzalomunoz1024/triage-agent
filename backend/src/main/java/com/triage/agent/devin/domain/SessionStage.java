package com.triage.agent.devin.domain;

import com.fasterxml.jackson.databind.JsonNode;

/** Turns Devin's session status into the triage's stage and a sentence for the user. */
public final class SessionStage {

    public record Mapped(TriageStage stage, String note) {
    }

    private static final Mapped ASKED = new Mapped(TriageStage.NEEDS_YOU,
            "Devin asked for more from the cluster. Approve or decline it.");

    private SessionStage() {
    }

    /**
     * @param current        the stage the triage is in now
     * @param pendingRequest Devin asked for more evidence and the user has not answered yet
     */
    public static Mapped of(DevinSession session, TriageStage current, boolean pendingRequest) {
        String status = session.status() == null ? "" : session.status();
        String detail = session.statusDetail() == null ? "" : session.statusDetail();
        boolean answered = answered(session);
        return switch (status) {
            case "new", "claimed" -> new Mapped(TriageStage.STARTING, "Devin is starting a machine");
            case "resuming" -> new Mapped(TriageStage.STARTING, "Devin is waking up");
            case "running" -> switch (detail) {
                case "waiting_for_user" -> pendingRequest ? ASKED
                        // Devin often stops in "waiting" rather than "finished" once it has answered
                        : answered ? new Mapped(TriageStage.DONE,
                                "Devin has answered and is waiting in case you want more")
                                : new Mapped(TriageStage.NEEDS_YOU, "Devin is waiting for your reply");
                case "waiting_for_approval" -> new Mapped(TriageStage.NEEDS_YOU,
                        "Devin is waiting for an approval in Devin");
                case "finished" -> new Mapped(TriageStage.DONE, "Devin finished");
                default -> pendingRequest ? ASKED : new Mapped(TriageStage.RUNNING, "Devin is working");
            };
            case "exit" -> new Mapped(TriageStage.DONE, "Devin finished");
            case "error" -> new Mapped(TriageStage.FAILED, "Devin reported an error in the session");
            case "suspended" -> (current == TriageStage.DONE || answered)
                    && ("inactivity".equals(detail) || "user_request".equals(detail) || detail.isEmpty())
                            ? new Mapped(TriageStage.DONE, "Devin finished. A message wakes the session.")
                            : new Mapped(TriageStage.SUSPENDED, suspendedNote(detail));
            default -> new Mapped(current, "Devin reported status " + status);
        };
    }

    /**
     * The structured answer holds a conclusion, not just the empty shape or a report of progress.
     * A root cause is a conclusion. A summary alone is one only when no step of Devin's plan is
     * still open: Devin may well write a summary of where it stands while it works.
     */
    public static boolean answered(DevinSession session) {
        JsonNode output = session.structuredOutput();
        if (output == null || !output.isObject()) {
            return false;
        }
        if (hasText(output.path("root_cause"))) {
            return true;
        }
        DevinProgress progress = DevinProgress.from(output);
        return hasText(output.path("summary")) && (progress == null || !progress.unfinished());
    }

    private static boolean hasText(JsonNode node) {
        return node.isTextual() && !node.asText().isBlank();
    }

    private static String suspendedNote(String detail) {
        return switch (detail) {
            case "inactivity" -> "Devin went to sleep after a period of inactivity. Send a message to wake it.";
            case "user_request" -> "The session was paused from Devin. Send a message to wake it.";
            case "usage_limit_exceeded", "org_usage_limit_exceeded", "user_usage_limit_exceeded",
                    "total_session_limit_exceeded" -> "Devin stopped: a usage limit was reached (" + detail + ").";
            case "out_of_credits", "out_of_quota", "no_quota_allocation", "payment_declined", "contract_expired" ->
                "Devin stopped: the organization has no capacity left (" + detail + ").";
            default -> "Devin paused the session" + (detail.isEmpty() ? "." : " (" + detail + ").");
        };
    }
}
