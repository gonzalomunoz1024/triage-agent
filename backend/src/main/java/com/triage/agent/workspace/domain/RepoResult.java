package com.triage.agent.workspace.domain;

import java.util.List;

/**
 * What happened when a repository was asked for.
 *
 * @param repo   the repository as it is now
 * @param cloned true when it was cloned by this request, false when it was already there
 * @param notes  short sentences on what was done and what was left alone, in order
 * @param ok     false when the repository is there but something asked for could not be done,
 *               such as switching branch over uncommitted changes
 */
public record RepoResult(Repo repo, boolean cloned, List<String> notes, boolean ok) {
}
