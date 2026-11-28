package com.triage.agent.bridge.domain;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The steps an agent intends to take, and how far it is with each, as it shows them to the person.
 * The agent sends the whole plan every time something in it changes.
 *
 * @param steps in the order they will be done
 */
public record Plan(List<Step> steps) {

    public static final String PENDING = "pending";
    public static final String IN_PROGRESS = "in_progress";
    public static final String DONE = "done";
    /** Dropped: it turned out not to be needed. */
    public static final String SKIPPED = "skipped";

    static final int MAX_STEPS = 12;
    static final int MAX_TEXT_CHARS = 200;

    /**
     * @param text   the step, in a few words
     * @param status one of the constants of {@link Plan}
     */
    public record Step(String text, String status) {
    }

    public Plan {
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    /** How many steps are finished, one way or the other. */
    public long settled() {
        return steps.stream().filter(step -> DONE.equals(step.status()) || SKIPPED.equals(step.status())).count();
    }

    /**
     * Reads the input of an {@code update_plan} call. Models fill such forms loosely: a step may
     * arrive as plain text, its state under another name, and the list as one string of lines.
     *
     * @throws IllegalArgumentException with a message the model can act on, when there is no step
     */
    public static Plan from(Map<String, Object> input) {
        Map<String, Object> given = input == null ? Map.of() : input;
        Object listed = first(given, "steps", "plan", "items", "todos");
        List<Step> steps = new ArrayList<>();
        if (listed instanceof Collection<?> items) {
            for (Object item : items) {
                Step step = step(item);
                if (step != null && steps.size() < MAX_STEPS) {
                    steps.add(step);
                }
            }
        } else if (listed != null) {
            String.valueOf(listed).lines().map(Plan::step).filter(step -> step != null).limit(MAX_STEPS).forEach(steps::add);
        }
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("update_plan needs steps: a list of {step, status}.");
        }
        return new Plan(steps);
    }

    private static Step step(Object item) {
        if (item instanceof Map<?, ?> fields) {
            String text = text(first(fields, "step", "text", "title", "content", "description"));
            return text.isEmpty() ? null : new Step(text, status(first(fields, "status", "state")));
        }
        String line = text(item);
        // a line of a written list: "- [x] read the logs", "2. check the config"
        String status = line.matches("^[-*]?\\s*\\[[xX]\\].*") ? DONE : PENDING;
        String text = line.replaceFirst("^(?:[-*]|\\d+[.)])?\\s*(?:\\[[ xX]?\\])?\\s*", "");
        return text.isEmpty() ? null : new Step(text, status);
    }

    private static String status(Object value) {
        String said = value == null ? "" : String.valueOf(value).strip().toLowerCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
        return switch (said) {
            case "done", "completed", "complete", "finished" -> DONE;
            case "in_progress", "doing", "active", "running", "current", "started" -> IN_PROGRESS;
            case "skipped", "cancelled", "canceled", "dropped", "not_needed" -> SKIPPED;
            default -> PENDING;
        };
    }

    private static Object first(Map<?, ?> given, String... names) {
        for (String name : names) {
            Object value = given.get(name);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String text(Object value) {
        String text = value == null ? "" : String.valueOf(value).strip();
        return text.length() <= MAX_TEXT_CHARS ? text : text.substring(0, MAX_TEXT_CHARS - 1) + "…";
    }
}
