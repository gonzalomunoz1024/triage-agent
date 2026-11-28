package com.triage.agent.devin.domain;

/** The file name a repository's uploaded contents get. */
public final class RepoArchiveName {

    private RepoArchiveName() {
    }

    public static String of(RepoTarget repo) {
        String name = repo.repo().replaceAll("[^A-Za-z0-9._-]+", "__");
        String branch = repo.branch() == null ? "" : "@" + repo.branch().replaceAll("[^A-Za-z0-9._-]+", "_");
        return "repo-" + name + branch + ".zip";
    }
}
