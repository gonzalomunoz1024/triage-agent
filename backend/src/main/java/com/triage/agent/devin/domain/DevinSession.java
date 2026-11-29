package com.triage.agent.devin.domain;

import java.util.List;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A Devin session as the v3 API reports it.
 *
 * @param status       {@code new}, {@code claimed}, {@code running}, {@code exit}, {@code error},
 *                     {@code suspended} or {@code resuming}
 * @param statusDetail for running: {@code working}, {@code waiting_for_user}, {@code waiting_for_approval},
 *                     {@code finished}; for suspended: the reason
 * @param updatedAt    Devin's own {@code updated_at} for the session, as it sent it; 0 when it sent none.
 *                     It is only compared with the one before, to notice that something moved
 */
public record DevinSession(String sessionId, String url, String title, String status, String statusDetail,
        double acusConsumed, List<PullRequest> pullRequests, JsonNode structuredOutput, long updatedAt) {

    public DevinSession {
        pullRequests = pullRequests == null ? List.of() : List.copyOf(pullRequests);
    }

    public DevinSession(String sessionId, String url, String title, String status, String statusDetail,
            double acusConsumed, List<PullRequest> pullRequests, JsonNode structuredOutput) {
        this(sessionId, url, title, status, statusDetail, acusConsumed, pullRequests, structuredOutput, 0);
    }

    public record PullRequest(String url, String state) {
    }
}
