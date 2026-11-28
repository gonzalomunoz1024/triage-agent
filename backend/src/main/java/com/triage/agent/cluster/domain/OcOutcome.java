package com.triage.agent.cluster.domain;

/**
 * The answer to one command an agent asked for.
 *
 * @param commandLine the command exactly as it ran (or as it was asked for, when blocked)
 * @param text        what the agent is told: the output, or why nothing ran
 */
public record OcOutcome(Kind kind, String commandLine, String text) {

    public enum Kind {
        /** The command ran and exited with 0. */
        OK,
        /** The command ran and failed, timed out, or oc is not installed. */
        FAILED,
        /** The policy refused the command; nothing ran. */
        BLOCKED
    }
}
