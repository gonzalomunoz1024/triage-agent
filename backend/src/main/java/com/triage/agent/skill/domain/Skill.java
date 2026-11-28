package com.triage.agent.skill.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A written way of doing one kind of job, which the person attaches to a message with {@code !}.
 * A skill is a Markdown file: optional front matter with a name and a description, then the steps.
 *
 * @param id          what a prompt names it by: the file's name without {@code .md}, with the
 *                    repository's folder in front for a skill that comes from a repository
 * @param name        what the picker shows
 * @param description one line on when to use it
 * @param source      where it comes from: {@link #BUILT_IN}, {@link #YOURS}, or a repository's folder name
 * @param body        the steps, as the model is given them
 */
public record Skill(String id, String name, String description, String source, String body) {

    public static final String BUILT_IN = "built-in";
    public static final String YOURS = "yours";

    /** A longer skill is cut here: it rides along with every message it is attached to. */
    public static final int MAX_BODY_CHARS = 20_000;
    static final int MAX_DESCRIPTION_CHARS = 200;

    private static final String FENCE = "---";

    /**
     * Reads one skill file.
     *
     * @param id   see {@link #id()}
     * @param text the file's content
     */
    public static Skill parse(String id, String source, String text) {
        String name = null;
        String description = null;
        List<String> lines = new ArrayList<>(text.replace("\r\n", "\n").strip().lines().toList());
        if (!lines.isEmpty() && lines.get(0).strip().equals(FENCE)) {
            int end = 1;
            while (end < lines.size() && !lines.get(end).strip().equals(FENCE)) {
                String line = lines.get(end++);
                int colon = line.indexOf(':');
                if (colon <= 0) {
                    continue;
                }
                String key = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
                String value = unquoted(line.substring(colon + 1).strip());
                if (key.equals("name") && !value.isEmpty()) {
                    name = value;
                } else if (key.equals("description") && !value.isEmpty()) {
                    description = value;
                }
            }
            lines = end < lines.size() ? lines.subList(end + 1, lines.size()) : List.of();
        }
        String body = String.join("\n", lines).strip();
        if (name == null) {
            // a file without front matter is named by its first heading, else by its file name
            name = lines.stream().map(String::strip).filter(line -> line.startsWith("# ")).findFirst()
                    .map(line -> line.substring(2).strip()).filter(heading -> !heading.isEmpty())
                    .orElseGet(() -> readable(id));
        }
        if (description == null) {
            description = lines.stream().map(String::strip)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#") && !line.startsWith("```"))
                    .findFirst().orElse("");
        }
        if (description.length() > MAX_DESCRIPTION_CHARS) {
            description = description.substring(0, MAX_DESCRIPTION_CHARS - 1) + "…";
        }
        if (body.length() > MAX_BODY_CHARS) {
            body = body.substring(0, MAX_BODY_CHARS) + "\n[The rest of this skill was cut: it is longer than "
                    + MAX_BODY_CHARS + " characters.]";
        }
        return new Skill(id, name, description, source, body);
    }

    /** {@code repo/what-changed} reads as {@code What changed}. */
    static String readable(String id) {
        String last = id.substring(id.lastIndexOf('/') + 1).replace('-', ' ').replace('_', ' ').strip();
        return last.isEmpty() ? id : Character.toUpperCase(last.charAt(0)) + last.substring(1);
    }

    private static String unquoted(String value) {
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"") || value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1).strip();
        }
        return value;
    }
}
