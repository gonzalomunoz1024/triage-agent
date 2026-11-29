package com.triage.agent.devin.domain;

/**
 * One repository the triage is about.
 *
 * @param repo           {@code owner/name}, as Devin and GitHub name it
 * @param branch         the branch to look at and to open a pull request against; null for the default branch
 * @param role           code (CI) or deploy (CD) repository
 * @param devinHasAccess Devin's organization has this repository synced, so Devin clones it itself. When false
 *                       the app fetches it on this Mac and uploads its contents to the session
 * @param localPath      optional: an existing checkout on this Mac to upload instead of cloning
 */
public record RepoTarget(String repo, String branch, Role role, boolean devinHasAccess, String localPath) {

    public enum Role {
        /** Source code, build and tests: owns code defects. */
        CODE,
        /** Helm chart and per-environment values: owns runtime configuration. */
        DEPLOY
    }

    public RepoTarget {
        repo = repo == null ? "" : repo.trim();
        branch = branch == null || branch.isBlank() ? null : branch.trim();
        role = role == null ? Role.CODE : role;
        localPath = localPath == null || localPath.isBlank() ? null : localPath.trim();
    }

    /** The last part of {@code owner/name}. */
    public String shortName() {
        return shortNameOf(repo);
    }

    public static String shortNameOf(String repo) {
        int slash = repo.lastIndexOf('/');
        return slash < 0 ? repo : repo.substring(slash + 1);
    }

    public String describeBranch() {
        return branch == null ? "default branch" : branch;
    }
}
