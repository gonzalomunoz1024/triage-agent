package com.triage.agent.devin.domain;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One line of a triage's history, as the user sees it.
 *
 * @param kind  {@code step} (the app did something), {@code devin} (Devin said something),
 *              {@code progress} (Devin started a step of its plan), {@code user} (a follow-up the user
 *              sent), {@code warning} or {@code error}
 * @param files the names of the gathered files that went with this line: the pictures of a message
 */
public record TimelineEntry(Instant at, String kind, String text,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> files) {

    public TimelineEntry {
        // a line kept before pictures could go with a message has none
        files = files == null ? List.of() : List.copyOf(files);
    }

    public TimelineEntry(Instant at, String kind, String text) {
        this(at, kind, text, List.of());
    }

    public static final String STEP = "step";
    public static final String DEVIN = "devin";
    public static final String PROGRESS = "progress";
    public static final String USER = "user";
    public static final String WARNING = "warning";
    public static final String ERROR = "error";
}
