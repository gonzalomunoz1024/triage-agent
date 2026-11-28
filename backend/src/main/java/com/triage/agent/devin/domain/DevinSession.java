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
 */
public record DevinSession(String sessionId, String url, String title, String status, String statusDetail,
        double acusConsumed, List<PullRequest> pullRequests, JsonNode structuredOutput) {

    public DevinSession {
        pullRequests = pullRequests == null ? List.of() : List.copyOf(pullRequests);
    }

    public record PullRequest(String url, String state) {
    }
}
