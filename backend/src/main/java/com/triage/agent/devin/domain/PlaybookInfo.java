package com.triage.agent.devin.domain;

/**
 * The playbook a session runs with.
 *
 * @param playbookId the Devin playbook id, or null when the text was put in the prompt instead
 * @param source     where it came from
 * @param title      its title
 * @param body       its text (generated ones only; an existing playbook is not copied)
 * @param note       why the app chose this, when it was not what the user asked for
 */
public record PlaybookInfo(String playbookId, Source source, String title, String body, String note) {

    public enum Source {
        /** The user's own playbook. */
        PROVIDED,
        /** Generated from the repositories and created in Devin now. */
        GENERATED,
        /** Generated earlier for the same repositories and reused. */
        REUSED,
        /** Generated, but Devin would not store it, so the text went into the prompt. */
        INLINE,
        /** No playbook. */
        NONE
    }

    public static PlaybookInfo none() {
        return new PlaybookInfo(null, Source.NONE, null, null, null);
    }
}
