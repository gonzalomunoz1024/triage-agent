package com.triage.agent.workspace.domain;

import java.util.List;

/**
 * The folder where the app keeps repositories, and what is in it.
 *
 * @param directory    the workspace folder's full path
 * @param gitAvailable git was found on this machine
 * @param gitBase      what {@code owner/name} is cloned from, such as {@code https://github.com}
 * @param trustedHosts hosts a model may clone from without asking first
 * @param problem      a sentence the person can act on when something is missing; otherwise null
 */
public record WorkspaceStatus(String directory, boolean gitAvailable, String gitPath, String gitVersion,
        String gitBase, List<String> trustedHosts, List<Repo> repos, String problem) {
}
