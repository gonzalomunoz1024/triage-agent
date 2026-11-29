package com.triage.agent.devin.domain;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.triage.agent.bridge.domain.ToolRisk;

import lombok.With;

/**
 * Something this Mac is asked to run after a triage started: by Devin, in a message, or by the
 * user. Devin works in its own machines and cannot run anything here, so each request is a list of
 * command lines that the app runs with the user's own logins and answers with what they printed.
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
     * One command line of a request, as the kind that takes it planned it.
     *
     * @param line       the command as it was asked for
     * @param args       for an oc command, what will run after {@code oc}: the namespace and cluster of the
     *                   triage are already added. Empty for a kind that runs the line as it is
     * @param allowed    it may run at all; false when the rules of its kind refuse it
     * @param reason     why not, when it is not allowed; written for Devin as well as for the user
     * @param inScope    it stays inside the triage's own namespace and cluster
     * @param file       the evidence file holding its output, once it ran
     * @param ok         whether it succeeded, once it ran
     * @param kind       which kind of command it is: {@link #OC}, or the id of another kind
     * @param risk       how freely it may run, when it is allowed: {@link ToolRisk#ASK} runs without the
     *                   user when the switch for its kind is on, {@link ToolRisk#ALWAYS_ASK} always
     *                   waits for the user's own approval
     * @param riskReason one short sentence for the user on why it asks
     */
    @With
    public record Command(String line, List<String> args, boolean allowed, String reason, boolean inScope,
            String file, Boolean ok, String kind, @JsonInclude(JsonInclude.Include.NON_NULL) String risk,
            @JsonInclude(JsonInclude.Include.NON_NULL) String riskReason) {

        /** A read-only oc command: the only kind there was before a request could hold any command. */
        public static final String OC = "oc";

        public Command {
            args = args == null ? List.of() : List.copyOf(args);
            // a request saved before there were kinds holds oc commands only
            kind = kind == null || kind.isBlank() ? OC : kind;
            if (!allowed) {
                risk = null;
                riskReason = null;
            } else if (!ToolRisk.ASK.equals(risk) && !ToolRisk.ALWAYS_ASK.equals(risk)) {
                // saved before commands had a level: inside the triage it could run by itself, outside it asked
                risk = inScope ? ToolRisk.ASK : ToolRisk.ALWAYS_ASK;
            }
        }

        /** As a request was saved before there were kinds. */
        public Command(String line, List<String> args, boolean allowed, String reason, boolean inScope, String file,
                Boolean ok) {
            this(line, args, allowed, reason, inScope, file, ok, null, null, null);
        }

        /** A command the rules of its kind refuse. It never runs, and Devin is told the reason. */
        public static Command blocked(String kind, String line, List<String> args, String reason) {
            return new Command(line, args, false, reason, false, null, null, kind, null, null);
        }

        /**
         * A command that may run.
         *
         * @param risk whether it waits for the switch of its kind or for the user's own approval; a
         *             level that asks for nothing is taken as {@link ToolRisk#ASK}
         */
        public static Command runnable(String kind, String line, List<String> args, ToolRisk risk, boolean inScope) {
            boolean always = ToolRisk.ALWAYS_ASK.equals(risk.level());
            return new Command(line, args, true, null, inScope, null, null, kind,
                    always ? ToolRisk.ALWAYS_ASK : ToolRisk.ASK, risk.reason());
        }

        /** It may run, but only once the user has said so, whatever is switched on. */
        public boolean alwaysAsks() {
            return allowed && ToolRisk.ALWAYS_ASK.equals(risk);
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

    /** Every command that would run is of this kind. */
    public boolean only(String kind) {
        return runnable() && commands.stream().filter(Command::allowed).allMatch(command -> kind.equals(command.kind()));
    }
}
