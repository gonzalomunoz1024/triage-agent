package com.triage.agent.devin.domain;

import java.util.List;
import java.util.Map;

/**
 * The answer every Devin triage must end with, as a JSON Schema (Draft 7) passed to the session as
 * {@code structured_output_schema}. It matches the diagnosis contract the Copilot path uses, plus
 * the pull request, and a part for progress that Devin keeps current while it works.
 */
public final class TriageOutput {

    /**
     * Where Devin is while it works. It is not part of the answer: the person's app reads it on every
     * check of the session, because the API shows nothing else of what Devin is doing.
     */
    static final Map<String, Object> PROGRESS = Map.of(
            "type", "object",
            "description", "Where you are, kept current while you work so the person can follow. Update it "
                    + "each time you start or finish a step.",
            "properties", Map.of(
                    "now", Map.of("type", "string",
                            "description", "One sentence on what you are doing right now."),
                    "steps", Map.of("type", "array",
                            "description", "Your plan as 3 to 8 short steps, in order.",
                            "items", Map.of("type", "object",
                                    "required", List.of("text", "status"),
                                    "properties", Map.of(
                                            "text", Map.of("type", "string"),
                                            "status", Map.of("type", "string",
                                                    "enum", List.of("pending", "in_progress", "done", "skipped")))))));

    public static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "additionalProperties", true,
            "required", List.of("summary", "root_cause", "category", "confidence", "evidence"),
            "properties", Map.ofEntries(
                    Map.entry("summary", Map.of("type", "string",
                            "description", "One or two sentences a developer can read in a list.")),
                    Map.entry("root_cause", Map.of("type", "string",
                            "description", "What is wrong and why, citing the evidence.")),
                    Map.entry("category", Map.of("type", "string",
                            "enum", List.of("code", "config", "infrastructure", "dependency", "data", "unknown"),
                            "description", "code = fix in the code repository; config = fix in the deploy "
                                    + "repository (values, chart); infrastructure = outside both repositories.")),
                    Map.entry("confidence", Map.of("type", "integer", "minimum", 0, "maximum", 100,
                            "description", "How sure you are, from the evidence, not from intuition.")),
                    Map.entry("evidence", Map.of("type", "array", "items", Map.of("type", "string"),
                            "description", "Quoted log lines, events or file lines the conclusion rests on, each "
                                    + "with the file it came from.")),
                    Map.entry("suspected_files", Map.of("type", "array", "items", Map.of("type", "string"),
                            "description", "repo:path entries.")),
                    Map.entry("fix", Map.of("type", "string",
                            "description", "What the change does, or what a person must do when no change "
                                    + "was made.")),
                    Map.entry("fix_repo", Map.of("type", "string",
                            "description", "owner/name of the repository the fix belongs in.")),
                    Map.entry("pull_request_url", Map.of("type", "string",
                            "description", "The pull request you opened, if any.")),
                    Map.entry("patch", Map.of("type", "string",
                            "description", "Only when the fix belongs in a repository you could not push to: the "
                                    + "exact change as a unified diff (git diff format, paths relative to the "
                                    + "repository root), so the person can apply it with git apply.")),
                    Map.entry("verification", Map.of("type", "string",
                            "description", "How you checked the fix (tests run, chart rendered) and the result.")),
                    Map.entry("needs_human", Map.of("type", "string",
                            "description", "Anything only a person can do, such as a cluster change or an access "
                                    + "request. Empty when nothing.")),
                    Map.entry("progress", PROGRESS)));

    private TriageOutput() {
    }
}
