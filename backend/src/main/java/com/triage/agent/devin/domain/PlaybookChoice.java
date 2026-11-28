package com.triage.agent.devin.domain;

/**
 * How the session is guided.
 *
 * @param mode       use an existing playbook, generate one from the repositories, or none
 * @param playbookId the existing playbook (mode {@code EXISTING})
 * @param customBody the generated text as the user edited it (mode {@code GENERATE}); null to use the
 *                   text the app generates
 */
public record PlaybookChoice(Mode mode, String playbookId, String customBody) {

    public enum Mode {
        EXISTING,
        GENERATE,
        NONE
    }

    public PlaybookChoice {
        mode = mode == null ? Mode.GENERATE : mode;
        playbookId = playbookId == null || playbookId.isBlank() ? null : playbookId.trim();
        customBody = customBody == null || customBody.isBlank() ? null : customBody;
    }

    public static PlaybookChoice generate() {
        return new PlaybookChoice(Mode.GENERATE, null, null);
    }
}
