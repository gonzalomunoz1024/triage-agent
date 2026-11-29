package com.triage.agent.project.domain;

/**
 * One repository a project picks.
 *
 * @param name   its folder in the workspace
 * @param origin where it was cloned from, without any credentials; null when not known
 * @param branch the branch to have checked out; null for whatever is checked out
 */
public record ProjectRepo(String name, String origin, String branch) {
}
