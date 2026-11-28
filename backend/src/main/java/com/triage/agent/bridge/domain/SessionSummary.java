package com.triage.agent.bridge.domain;

import java.time.Instant;
import java.util.List;

/**
 * One line of the list of sessions: enough to show it and to pick it, without what was said.
 *
 * @param title    the first thing the person said, shortened
 * @param updated  when something last happened in it
 * @param messages how many times the person wrote
 * @param state    one of the constants below
 * @param agent    the agent that answered last, as it was named then; null before the first prompt
 * @param repos    the repositories picked for the session
 * @param clusters the cluster logins picked for the session
 */
public record SessionSummary(String id, String title, Instant created, Instant updated, int messages, String state,
        String agent, List<String> repos, List<String> clusters) {

    /** The agent is answering. */
    public static final String WORKING = "working";
    /** The agent waits for the person: an approval or a question. */
    public static final String WAITING = "waiting";
    public static final String ANSWERED = "answered";
    /** Answered, and the answer came with a findings report. */
    public static final String FINDINGS = "findings";
    public static final String FAILED = "failed";
    /** The person stopped it. */
    public static final String STOPPED = "stopped";
    /** The app went away while it was answering. */
    public static final String INTERRUPTED = "interrupted";

    public static final int TITLE_CHARS = 80;

    public SessionSummary {
        repos = repos == null ? List.of() : List.copyOf(repos);
        clusters = clusters == null ? List.of() : List.copyOf(clusters);
    }

    /** A session's title: the first line of the first thing said in it. */
    public static String titleOf(String prompt) {
        String line = prompt == null ? "" : prompt.strip().lines().findFirst().orElse("").strip();
        return line.length() <= TITLE_CHARS ? line : line.substring(0, TITLE_CHARS - 1) + "…";
    }
}
