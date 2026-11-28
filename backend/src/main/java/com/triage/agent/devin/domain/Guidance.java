package com.triage.agent.devin.domain;

/**
 * A skill the person attached to the prompt: a written way of doing one kind of job. Devin is told
 * to follow it, next to the playbook.
 *
 * @param name what the person knows it by
 * @param body the steps, as Devin is given them
 */
public record Guidance(String name, String body) {

    /** The most one skill adds to a prompt, the same as for an agent in VS Code. */
    public static final int MAX_BODY_CHARS = 20_000;
    static final int MAX_NAME_CHARS = 120;

    public Guidance {
        name = name == null || name.isBlank() ? "Skill" : name.strip().lines().findFirst().orElse("Skill");
        if (name.length() > MAX_NAME_CHARS) {
            name = name.substring(0, MAX_NAME_CHARS);
        }
        body = body == null ? "" : body.strip();
        if (body.length() > MAX_BODY_CHARS) {
            body = body.substring(0, MAX_BODY_CHARS) + "\n[cut]";
        }
    }
}
