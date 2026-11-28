package com.triage.agent.devin.domain;

/** A Devin playbook. */
public record Playbook(String playbookId, String title, String body, String macro) {
}
