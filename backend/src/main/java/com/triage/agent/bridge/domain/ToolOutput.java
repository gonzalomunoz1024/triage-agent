package com.triage.agent.bridge.domain;

/**
 * What a tool hands back.
 *
 * @param content the text the model reads
 * @param outcome {@link #OK}, {@link #FAILED} (it ran and went wrong), {@link #BLOCKED} (the app
 *                refused to run it) or {@link #DENIED} (the person said no); shown to the person,
 *                not to the model
 */
public record ToolOutput(String content, String outcome) {

    public static final String OK = "ok";
    public static final String FAILED = "failed";
    public static final String BLOCKED = "blocked";
    public static final String DENIED = "denied";

    public static ToolOutput ok(String content) {
        return new ToolOutput(content, OK);
    }

    public static ToolOutput failed(String content) {
        return new ToolOutput(content, FAILED);
    }
}
