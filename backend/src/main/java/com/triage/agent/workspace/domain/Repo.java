package com.triage.agent.workspace.domain;

/**
 * One repository in the workspace folder, as git reports it right now.
 *
 * @param name         its folder name in the workspace
 * @param path         the folder's full path
 * @param origin       the URL it was cloned from, without credentials; null when it has no origin
 * @param host         the server it was cloned from; null when unknown
 * @param branch       the branch checked out; null when a commit is checked out by itself
 * @param commit       short id of the commit checked out; null in a repository with no commits
 * @param committedAt  ISO time of that commit
 * @param subject      first line of that commit's message
 * @param upstream     the remote branch this branch follows, such as {@code origin/main}
 * @param ahead        commits here that the upstream does not have; null without an upstream
 * @param behind       commits on the upstream that are not here, as of the last fetch
 * @param changedFiles files with uncommitted changes, untracked ones included
 * @param fetchedAt    ISO time of the last fetch; null when unknown
 */
public record Repo(String name, String path, String origin, String host, String branch, String commit,
        String committedAt, String subject, String upstream, Integer ahead, Integer behind, int changedFiles,
        String fetchedAt) {

    public boolean dirty() {
        return changedFiles > 0;
    }
}
