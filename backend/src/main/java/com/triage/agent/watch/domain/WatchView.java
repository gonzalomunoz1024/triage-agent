package com.triage.agent.watch.domain;

import java.time.Instant;
import java.util.List;

/**
 * A watch and how its last look went.
 *
 * @param state     {@code starting} until it has looked once, then {@code ok}, {@code paused},
 *                  {@code login_expired} or {@code failing}
 * @param problem   why it is not {@code ok}, in a sentence for the person; otherwise null
 * @param checkedAt when it last looked
 * @param pods      how many pods it saw then
 * @param unhealthy how many of them were not ready or were waiting on something
 * @param open      how many of its signals are open
 */
public record WatchView(String id, String context, String cluster, String namespace, String selector,
        List<String> patterns, boolean paused, Instant createdAt, String state, String problem, Instant checkedAt,
        int pods, int unhealthy, int open) {

    public static final String STARTING = "starting";
    public static final String OK = "ok";
    public static final String PAUSED = "paused";
    public static final String LOGIN_EXPIRED = "login_expired";
    public static final String FAILING = "failing";
}
