package com.triage.agent.bridge.domain;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * What an investigation concluded, as the agent reports it at the end.
 *
 * @param summary    what is wrong, in a sentence or two
 * @param rootCause  why it happens
 * @param locations  where in the code or configuration the cause is
 * @param evidence   the lines, log excerpts or command results the conclusion rests on
 * @param fix        what to change, or empty when the agent has no fix to suggest
 * @param confidence 0 to 100
 * @param notChecked what the agent could not verify
 */
public record Findings(String summary, String rootCause, List<Location> locations, List<String> evidence, String fix,
        int confidence, List<String> notChecked) {

    /** @param line 1-based, or null when the whole file is meant */
    public record Location(String file, Integer line, String note) {
    }

    /**
     * The lists are always there, empty when there is nothing to list, and are always written out:
     * the page reads them without asking first. A report about a cluster alone has no file to
     * point at, and one that arrived without its {@code locations} once left the page white.
     */
    public Findings {
        summary = summary == null ? "" : summary;
        rootCause = rootCause == null ? "" : rootCause;
        locations = locations == null ? List.of() : List.copyOf(locations);
        evidence = evidence == null ? List.of() : List.copyOf(evidence);
        notChecked = notChecked == null ? List.of() : List.copyOf(notChecked);
    }

    private static final Pattern FILE_LINE = Pattern.compile("^(.+?):(\\d+)(?::\\d+)?(?:\\s+(.*))?$");
    static final int MAX_ITEMS = 20;
    static final int MAX_TEXT_CHARS = 4_000;

    /**
     * Reads the input of a {@code report_findings} call. Models fill such forms loosely, so a
     * number may arrive as text, a list as one string, and a location as {@code path:line}.
     *
     * @throws IllegalArgumentException with a message the model can act on, when something that
     *                                  must be there is missing
     */
    public static Findings from(Map<String, Object> input) {
        Map<String, Object> given = input == null ? Map.of() : input;
        String summary = text(given.get("summary"));
        String rootCause = text(first(given, "rootCause", "root_cause", "cause"));
        if (summary.isEmpty() && rootCause.isEmpty()) {
            throw new IllegalArgumentException("report_findings needs a summary and a rootCause.");
        }
        Object confidence = given.get("confidence");
        if (confidence == null) {
            throw new IllegalArgumentException("report_findings needs a confidence from 0 to 100.");
        }
        return new Findings(summary.isEmpty() ? rootCause : summary, rootCause,
                locations(first(given, "locations", "location", "files")), strings(given.get("evidence")),
                text(first(given, "fix", "suggestedFix", "suggested_fix")), percent(confidence),
                strings(first(given, "notChecked", "not_checked", "unverified")));
    }

    private static Object first(Map<String, Object> given, String... names) {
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

    private static int percent(Object value) {
        double number;
        if (value instanceof Number given) {
            number = given.doubleValue();
        } else {
            try {
                number = Double.parseDouble(String.valueOf(value).replace("%", "").strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("confidence must be a number from 0 to 100.");
            }
        }
        // a model that thinks in fractions says 0.8 for 80
        if (number > 0 && number <= 1 && !(value instanceof Integer)) {
            number *= 100;
        }
        return (int) Math.max(0, Math.min(100, Math.round(number)));
    }

    private static List<String> strings(Object value) {
        List<String> all = new ArrayList<>();
        if (value instanceof Collection<?> items) {
            items.forEach(item -> all.add(text(item)));
        } else if (value != null) {
            all.add(text(value));
        }
        return all.stream().filter(item -> !item.isEmpty()).limit(MAX_ITEMS).toList();
    }

    private static List<Location> locations(Object value) {
        List<Location> all = new ArrayList<>();
        Collection<?> items = value instanceof Collection<?> many ? many : value == null ? List.of() : List.of(value);
        for (Object item : items) {
            Location location = location(item);
            if (location != null && all.size() < MAX_ITEMS) {
                all.add(location);
            }
        }
        return List.copyOf(all);
    }

    private static Location location(Object item) {
        if (item instanceof Map<?, ?> fields) {
            String file = text(firstOf(fields, "file", "path", "filePath"));
            if (file.isEmpty()) {
                return null;
            }
            Integer line = line(firstOf(fields, "line", "startLine", "lineNumber"));
            String note = text(firstOf(fields, "note", "why", "description"));
            Matcher inline = FILE_LINE.matcher(file);
            if (line == null && inline.matches()) {
                return new Location(inline.group(1), Integer.valueOf(inline.group(2)), note);
            }
            return new Location(file, line, note);
        }
        String written = text(item);
        if (written.isEmpty()) {
            return null;
        }
        Matcher inline = FILE_LINE.matcher(written);
        return inline.matches()
                ? new Location(inline.group(1), Integer.valueOf(inline.group(2)), inline.group(3) == null ? "" : inline.group(3))
                : new Location(written, null, "");
    }

    private static Object firstOf(Map<?, ?> fields, String... names) {
        for (String name : names) {
            Object value = fields.get(name);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static Integer line(Object value) {
        if (value instanceof Number number) {
            return number.intValue() > 0 ? number.intValue() : null;
        }
        if (value == null) {
            return null;
        }
        try {
            int line = Integer.parseInt(String.valueOf(value).strip());
            return line > 0 ? line : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
