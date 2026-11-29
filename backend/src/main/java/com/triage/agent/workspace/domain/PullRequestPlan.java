package com.triage.agent.workspace.domain;

import java.util.List;
import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Where one repository of the workspace stands on the way to a pull request: what is not committed
 * yet, what is committed and not pushed, and where the pull request is created once the branch is
 * on the server.
 *
 * <p>A pull request never starts on the branch the work started from. The app makes a branch of
 * its own for it and notes, in the repository's git settings, which branch that one was cut from.
 * Such a branch is called an own branch here.
 *
 * <p>Every field is written out, the empty ones as null or an empty list.
 *
 * @param name         the repository's folder name, as it was asked for
 * @param branch       the branch checked out; null when a commit is checked out by itself
 * @param base         the branch a pull request would ask to merge into: on an own branch the one
 *                     it was cut from, otherwise the checked-out branch itself
 * @param ownBranch    the checked-out branch was made by the app for a pull request, so commits
 *                     may go onto it and it may be pushed
 * @param changedFiles files with uncommitted changes, untracked ones included
 * @param unpushed     commits a push would send: on an own branch the ones its upstream does not
 *                     have, or the ones the base does not have while it was never pushed; on any
 *                     other branch the ones its upstream does not have, 0 without an upstream
 * @param pushed       an own branch that is on the server
 * @param commits      the commits counted in {@code unpushed}, newest first, at most 20
 * @param identity     the name and email git would put on a commit here
 * @param remote       the server the repository was cloned from
 * @param url          where the pull request from {@code branch} into {@code base} is created, or
 *                     seen, in a browser; null until the branch is pushed, and when the server's
 *                     address is not known
 * @param title        what the page at {@code url} is filled in with: the first line of the oldest
 *                     commit on the branch that the base does not have; null when there is none
 * @param description  the rest of that commit's message; null when it has no more than one line
 * @param problem      a sentence the person can act on when nothing can be done here
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PullRequestPlan(String name, String branch, String base, boolean ownBranch, int changedFiles,
        int unpushed, boolean pushed, List<Commit> commits, Identity identity, Remote remote, String url,
        String title, String description, String problem) {

    /**
     * One commit, as a line in a list.
     *
     * @param id      its short id
     * @param subject the first line of its message
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Commit(String id, String subject) {
    }

    /**
     * Who git would say made a commit here. Either part is null when it is not set.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Identity(String name, String email) {
    }

    /**
     * The server behind {@code origin}.
     *
     * @param host its name; null for a folder on this machine and when there is no origin
     * @param kind which kind of server it is, which decides the shape of {@code url}
     * @param web  the repository's page there, {@code https://host/owner/repo}, never with a user
     *             name in it; null when unknown
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Remote(String host, HostKind kind, String web) {

        public static final Remote NONE = new Remote(null, HostKind.UNKNOWN, null);
    }

    /** The kinds of server the app knows how to open a pull request page on. Written in small letters. */
    public enum HostKind {
        GITHUB, GITLAB, BITBUCKET, UNKNOWN;

        @JsonValue
        public String word() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** The kind this word names; null for any other word. */
        public static HostKind of(String word) {
            for (HostKind kind : values()) {
                if (kind != UNKNOWN && kind.word().equalsIgnoreCase(word == null ? "" : word.strip())) {
                    return kind;
                }
            }
            return null;
        }
    }

    /** A repository nothing can be done with, and why. */
    public static PullRequestPlan unknown(String name, String problem) {
        return new PullRequestPlan(name, null, null, false, 0, 0, false, List.of(), new Identity(null, null),
                Remote.NONE, null, null, null, problem);
    }
}
