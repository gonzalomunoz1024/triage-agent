package com.triage.agent.devin.domain;

/** Turns Devin's session status into the triage's stage and a sentence for the user. */
public final class SessionStage {

    public record Mapped(TriageStage stage, String note) {
    }

    private SessionStage() {
    }

    public static Mapped of(DevinSession session, TriageStage current) {
        String status = session.status() == null ? "" : session.status();
        String detail = session.statusDetail() == null ? "" : session.statusDetail();
        return switch (status) {
            case "new", "claimed" -> new Mapped(TriageStage.STARTING, "Devin is starting a machine");
            case "resuming" -> new Mapped(TriageStage.STARTING, "Devin is waking up");
            case "running" -> switch (detail) {
                case "waiting_for_user" -> new Mapped(TriageStage.NEEDS_YOU, "Devin is waiting for your reply");
                case "waiting_for_approval" -> new Mapped(TriageStage.NEEDS_YOU,
                        "Devin is waiting for an approval in Devin");
                case "finished" -> new Mapped(TriageStage.DONE, "Devin finished");
                default -> new Mapped(TriageStage.RUNNING, "Devin is working");
            };
            case "exit" -> new Mapped(TriageStage.DONE, "Devin finished");
            case "error" -> new Mapped(TriageStage.FAILED, "Devin reported an error in the session");
            case "suspended" -> current == TriageStage.DONE && "inactivity".equals(detail)
                    ? new Mapped(TriageStage.DONE, "Devin finished")
                    : new Mapped(TriageStage.SUSPENDED, suspendedNote(detail));
            default -> new Mapped(current, "Devin reported status " + status);
        };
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
