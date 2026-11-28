package com.triage.agent.devin.domain;

import java.time.Instant;
import java.util.List;

import lombok.With;

/**
 * More cluster evidence asked for after a triage started: by Devin, in a message, or by the user.
 * Devin cannot run anything on this Mac, so each request is a list of read-only oc commands that
 * the app runs with the user's own login and sends back.
 *
 * @param id       short id, unique within the triage
 * @param askedBy  {@link #DEVIN} or {@link #USER}
 * @param eventId  the Devin message that carried the request; null when the user asked
 * @param note     what happened, for the user, once it is no longer pending
 */
@With
public record EvidenceRequest(String id, String askedBy, String eventId, Instant askedAt, List<Command> commands,
        Status status, String note) {

    public static final String DEVIN = "devin";
    public static final String USER = "user";
    public static final int MAX_COMMANDS = 10;

    public enum Status {
        /** Waiting for the user to approve or decline. */
        PENDING,
        /** The commands are running, or the output is being sent. */
        RUNNING,
        /** The output was sent to Devin. */
        SENT,
        /** The user declined, and Devin was told. */
        DECLINED,
        /** Running or sending failed; it can be tried again. */
        FAILED
    }

    /**
     * @param line    the command as it was asked for
     * @param args    what will run after {@code oc}: the namespace and cluster of the triage are already added
     * @param allowed the read-only policy lets it run
     * @param reason  why not, when it is not allowed
     * @param inScope it stays inside the triage's own namespace and cluster, so it may run without asking
     *                when auto-collect is on
     * @param file    the evidence file holding its output, once it ran
     * @param ok      whether oc succeeded, once it ran
     */
    @With
    public record Command(String line, List<String> args, boolean allowed, String reason, boolean inScope,
            String file, Boolean ok) {

        public Command {
            args = args == null ? List.of() : List.copyOf(args);
        }
    }

    public EvidenceRequest {
        commands = commands == null ? List.of() : List.copyOf(commands);
    }

    public boolean open() {
        return status == Status.PENDING || status == Status.FAILED;
    }

    /** Something would actually run. */
    public boolean runnable() {
        return commands.stream().anyMatch(Command::allowed);
    }

    /** Every command that would run stays inside the triage's namespace and cluster. */
    public boolean inScope() {
        return runnable() && commands.stream().filter(Command::allowed).allMatch(Command::inScope);
    }
}
