package com.triage.agent.devin.domain;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * How the app follows a Devin session. Devin does not push anything, so the app asks: this says when
 * it last did, when that last showed something new, and when it asks again.
 *
 * @param checkedAt   when Devin last answered a check of this session
 * @param changedAt   when a check last found something new: a message, a status, progress, spending
 * @param nextCheckAt when the next check is due; null while the app is not watching the session
 * @param checks      how many checks Devin has answered
 * @param problem     why the newest check failed; null when it worked
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Watch(Instant checkedAt, Instant changedAt, Instant nextCheckAt, int checks, String problem) {

    public static final Watch NONE = new Watch(null, null, null, 0, null);

    /** Devin answered a check. When the next one is due is said once it is known. */
    public Watch checked(Instant at, boolean changed) {
        return new Watch(at, changed || changedAt == null ? at : changedAt, null, checks + 1, null);
    }

    /** A check got no usable answer. */
    public Watch failed(String why) {
        return new Watch(checkedAt, changedAt, null, checks, why);
    }

    /** The next check is due at this time; null when there will be none. */
    public Watch due(Instant at) {
        return new Watch(checkedAt, changedAt, at, checks, problem);
    }
}
