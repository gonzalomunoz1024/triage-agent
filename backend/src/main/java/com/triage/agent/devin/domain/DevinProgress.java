package com.triage.agent.devin.domain;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * What Devin says it is doing, read from the {@code progress} part of its structured output. Devin's
 * API has no feed of a session's steps, so the prompt asks Devin to keep this part current while it
 * works, and each check of the session reads it.
 *
 * @param now   one sentence on what Devin is doing right now; null when it did not say
 * @param steps Devin's plan, in order
 */
public record DevinProgress(@JsonInclude(JsonInclude.Include.NON_NULL) String now, List<Step> steps) {

    static final int MAX_STEPS = 12;
    static final int MAX_CHARS = 200;

    public static final String PENDING = "pending";
    public static final String IN_PROGRESS = "in_progress";
    public static final String DONE = "done";
    public static final String SKIPPED = "skipped";

    /** @param status {@code pending}, {@code in_progress}, {@code done} or {@code skipped} */
    public record Step(String text, String status) {
    }

    public DevinProgress {
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    /** The progress in a structured output, or null when it holds none that can be shown. */
    public static DevinProgress from(JsonNode output) {
        JsonNode progress = output == null ? null : output.get("progress");
        if (progress == null || !progress.isObject()) {
            return null;
        }
        List<Step> steps = new ArrayList<>();
        for (JsonNode step : progress.path("steps")) {
            // a plan written as plain sentences is still a plan
            String text = clip(step.isTextual() ? step.asText() : first(step, "text", "title", "step"));
            if (text != null && steps.size() < MAX_STEPS) {
                steps.add(new Step(text, status(step.path("status").asText(""))));
            }
        }
        String now = clip(first(progress, "now", "doing"));
        return now == null && steps.isEmpty() ? null : new DevinProgress(now, steps);
    }

    /** Devin still has a step of its plan open, so what it wrote so far is not its conclusion. */
    public boolean unfinished() {
        return steps.stream().anyMatch(step -> step.status().equals(PENDING) || step.status().equals(IN_PROGRESS));
    }

    /** The steps Devin has started since {@code before}, by what they say. */
    public List<Step> startedSince(DevinProgress before) {
        return steps.stream().filter(step -> step.status().equals(IN_PROGRESS))
                .filter(step -> before == null || before.steps().stream().noneMatch(
                        old -> old.text().equals(step.text()) && old.status().equals(IN_PROGRESS)))
                .toList();
    }

    private static String status(String said) {
        return switch (said.strip().toLowerCase().replace(' ', '_').replace('-', '_')) {
            case "done", "completed", "complete", "finished" -> DONE;
            case "in_progress", "doing", "active", "started", "running", "current" -> IN_PROGRESS;
            case "skipped", "cancelled", "canceled", "not_needed" -> SKIPPED;
            default -> PENDING;
        };
    }

    private static String first(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.path(field);
            if (value.isTextual() && !value.asText().isBlank()) {
                return value.asText();
            }
        }
        return null;
    }

    private static String clip(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String flat = text.replaceAll("\\s+", " ").strip();
        return flat.length() > MAX_CHARS ? flat.substring(0, MAX_CHARS - 1) + "…" : flat;
    }
}
