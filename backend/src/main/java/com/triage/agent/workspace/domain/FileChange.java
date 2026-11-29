package com.triage.agent.workspace.domain;

import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * One file that is different from the last commit of its repository.
 *
 * <p>Every field is written out, the empty ones as null: the page reads them without asking first.
 *
 * @param path      where the file is in the repository, with forward slashes
 * @param from      the path it had before it was renamed, otherwise null
 * @param additions lines put in; null when they cannot be counted (a binary file, a file too large
 *                  to read, a link, a folder with a repository of its own)
 * @param deletions lines taken out; null when additions is
 * @param binary    it is not text, so there are no lines to show
 * @param diff      the changed lines as unified hunks, from the first {@code @@}; null when it was
 *                  not asked for, when the file is binary, and when there is nothing to show
 * @param truncated the diff was cut at the limit, or left out because of it
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record FileChange(String path, String from, Status status, Integer additions, Integer deletions,
        boolean binary, String diff, boolean truncated) {

    /** What happened to the file, compared with the last commit. Written in small letters. */
    public enum Status {
        MODIFIED, ADDED, DELETED, RENAMED,
        /** git does not track it yet */
        UNTRACKED,
        /** a merge left it for the person to settle */
        CONFLICTED;

        @JsonValue
        public String word() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
