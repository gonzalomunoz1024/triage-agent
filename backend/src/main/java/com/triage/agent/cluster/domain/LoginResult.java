package com.triage.agent.cluster.domain;

/**
 * How a sign-in to a cluster went.
 *
 * @param message what {@code oc} said, or what the person can do about a failure
 */
public record LoginResult(boolean ok, String server, String message) {
}
