package com.triage.agent.workspace.domain;

import java.util.List;

/**
 * The branches a repository in the workspace can be switched to.
 *
 * @param repo     the repository's folder name
 * @param current  the branch checked out now, or null when none is
 * @param branches branch names, the most recently committed to first; at most a few hundred
 * @param total    how many there are in all
 * @param note     a sentence when the list could not be brought up to date, otherwise null
 */
public record RepoBranches(String repo, String current, List<String> branches, int total, String note) {
}
