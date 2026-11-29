package com.triage.agent.workspace.domain;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * What is different in one repository of the workspace right now, compared with its last commit:
 * staged and unstaged changes together, and the files git does not track yet. Ignored files are
 * left out.
 *
 * <p>Every field is written out, the empty ones as null or an empty list.
 *
 * @param name      the repository's folder name
 * @param branch    the branch checked out; null when a commit is checked out by itself
 * @param commit    short id of the last commit; null in a repository with no commits
 * @param upstream  the remote branch this branch follows, such as {@code origin/main}; null without one
 * @param ahead     commits here that the upstream does not have; null without an upstream
 * @param files     the changed files, by path
 * @param additions lines put in, over the listed files
 * @param deletions lines taken out, over the listed files
 * @param truncated more files changed than are listed
 * @param unpushed  commits a push would send, counted as {@link PullRequestPlan#unpushed} is
 * @param ownBranch the checked-out branch was made by the app for a pull request
 * @param problem   a sentence the person can act on when git could not say; the list is then empty
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record RepoChanges(String name, String branch, String commit, String upstream, Integer ahead,
        List<FileChange> files, int additions, int deletions, boolean truncated, int unpushed, boolean ownBranch,
        String problem) {

    /** A repository nothing can be said about, and why. */
    public static RepoChanges unknown(String name, String problem) {
        return new RepoChanges(name, null, null, null, null, List.of(), 0, 0, false, 0, false, problem);
    }
}
