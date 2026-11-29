package com.triage.agent.workspace.application;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.domain.PullRequestPlan.HostKind;

/**
 * What the app notes in a repository's own git settings about the branches it made for pull
 * requests, and what follows from it. A branch the app made carries the branch it was cut from
 * under {@code branch.<name>.triage-base}; any branch without that note is somebody else's, and
 * the app neither commits onto it nor pushes it.
 *
 * <p>Everything here only reads, except {@link #BASE_KEY} and {@link #KIND_KEY}, which name where
 * the notes are kept for the code that writes them.
 */
final class OwnBranch {

    /** In the section of a branch: the branch it was cut from. */
    static final String BASE_KEY = "triage-base";
    /** What kind of server origin is, as the server itself said after a push. */
    static final String KIND_KEY = "remote.origin.triage-host-kind";

    /** One question covers the notes and who git would name on a commit. */
    private static final String ASKED = "^(user\\.(name|email)|branch\\..*\\.triage-base|remote\\.origin\\.triage-host-kind)$";

    private OwnBranch() {
    }

    /** git in one repository, already told to take no lock. */
    @FunctionalInterface
    interface Git {
        ProcessRunner.Output run(String... args);
    }

    /**
     * @param bases     for each own branch, the branch it was cut from
     * @param hostKind  the kind of server, when a push has told; otherwise null
     * @param userName  the name git would put on a commit here; null when none is set
     * @param userEmail the email it would put there; null when none is set
     */
    record Notes(Map<String, String> bases, HostKind hostKind, String userName, String userEmail) {

        static final Notes NONE = new Notes(Map.of(), null, null, null);

        /** The branch this one was cut from, when the app made it; otherwise null. */
        String baseOf(String branch) {
            return branch == null ? null : bases.get(branch);
        }
    }

    /** Reads the notes. A repository git cannot answer for has none. */
    static Notes notes(Git git) {
        ProcessRunner.Output listed = git.run("config", "-z", "--get-regexp", ASKED);
        // git ends with 1 when nothing matches, which is the usual case
        if (!listed.succeeded()) {
            return Notes.NONE;
        }
        Map<String, String> bases = new HashMap<>();
        HostKind kind = null;
        String name = null;
        String email = null;
        // each entry is the key, a line break, the value, and a zero byte
        for (String entry : listed.stdout().split("\u0000")) {
            int split = entry.indexOf('\n');
            if (split < 0) {
                continue;
            }
            String key = entry.substring(0, split);
            String value = entry.substring(split + 1).strip();
            if (key.equals("user.name")) {
                // settings are listed from the widest to the nearest, and the nearest one counts
                name = value.isEmpty() ? null : value;
            } else if (key.equals("user.email")) {
                email = value.isEmpty() ? null : value;
            } else if (key.equals(KIND_KEY)) {
                kind = HostKind.of(value);
            } else if (key.startsWith("branch.") && key.endsWith("." + BASE_KEY) && !value.isEmpty()) {
                bases.put(key.substring("branch.".length(), key.length() - BASE_KEY.length() - 1), value);
            }
        }
        return new Notes(Map.copyOf(bases), kind, name, email);
    }

    /**
     * What the commits of an own branch are counted against while it was never pushed: the base as
     * the server last had it, or the base here when the server has none of that name.
     *
     * @return a full ref name, or null when there is no such branch anywhere
     */
    static String baseRef(Git git, String base) {
        if (base == null || base.isBlank()) {
            return null;
        }
        String remote = "refs/remotes/origin/" + base;
        String local = "refs/heads/" + base;
        ProcessRunner.Output listed = git.run("for-each-ref", "--format=%(refname)", remote, local);
        if (!listed.succeeded()) {
            return null;
        }
        // a pattern also matches what lies below it, so only the exact names count
        List<String> refs = listed.stdout().lines().map(String::strip).toList();
        return refs.contains(remote) ? remote : refs.contains(local) ? local : null;
    }

    /**
     * How many commits a push would send from the checked-out branch.
     *
     * @param branch the branch checked out; null when none is
     * @param ahead  commits its upstream does not have, as git status says; null without an upstream
     */
    static int unpushed(Git git, Notes notes, String branch, Integer ahead) {
        if (branch == null) {
            return 0;
        }
        if (ahead != null) {
            return ahead;
        }
        String ref = baseRef(git, notes.baseOf(branch));
        return ref == null ? 0 : count(git, ref + "..HEAD");
    }

    /** How many commits a range holds; 0 when git cannot say. */
    static int count(Git git, String range) {
        ProcessRunner.Output counted = git.run("rev-list", "--count", range);
        try {
            return counted.succeeded() ? Integer.parseInt(counted.stdout().strip()) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
