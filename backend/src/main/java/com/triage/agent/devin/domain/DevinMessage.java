package com.triage.agent.devin.domain;

/**
 * One message in a Devin session.
 *
 * @param source {@code devin} or {@code user}
 */
public record DevinMessage(String eventId, String source, String message, long createdAt) {

    public boolean fromDevin() {
        return "devin".equalsIgnoreCase(source);
    }
}
