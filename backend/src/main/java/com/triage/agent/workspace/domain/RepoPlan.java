package com.triage.agent.workspace.domain;

/**
 * What asking for a repository would do, worked out without touching the network.
 *
 * @param name        the workspace folder it would use
 * @param present     the folder already holds a repository, so nothing is cloned
 * @param host        where a clone would come from; null when nothing is cloned
 * @param trustedHost the host is one this workspace already uses, or is in the trusted list
 */
public record RepoPlan(String name, boolean present, String host, boolean trustedHost) {

    public boolean clonesFromNewHost() {
        return !present && host != null && !trustedHost;
    }
}
