package com.triage.agent.devin.domain;

import java.time.Instant;

/**
 * One line of a triage's history, as the user sees it.
 *
 * @param kind {@code step} (the app did something), {@code devin} (Devin said something),
 *             {@code user} (a follow-up the user sent), {@code warning} or {@code error}
 */
public record TimelineEntry(Instant at, String kind, String text) {

    public static final String STEP = "step";
    public static final String DEVIN = "devin";
    public static final String USER = "user";
    public static final String WARNING = "warning";
    public static final String ERROR = "error";
}
