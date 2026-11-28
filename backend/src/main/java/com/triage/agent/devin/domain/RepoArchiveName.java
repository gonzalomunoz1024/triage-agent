package com.triage.agent.devin.domain;

/** The file names a repository's uploaded contents get. A large repository is split into parts. */
public final class RepoArchiveName {

    private RepoArchiveName() {
    }

    /** The first (usually the only) archive. */
    public static String of(RepoTarget repo) {
        return base(repo) + ".zip";
    }

    /** Part {@code number}, counted from 1; part 1 is {@link #of}. */
    public static String part(RepoTarget repo, int number) {
        return number <= 1 ? of(repo) : base(repo) + ".part" + number + ".zip";
    }

    /** True when {@code fileName} is one of this repository's archives. */
    public static boolean belongsTo(RepoTarget repo, String fileName) {
        return fileName.equals(of(repo)) || fileName.startsWith(base(repo) + ".part") && fileName.endsWith(".zip");
    }

    private static String base(RepoTarget repo) {
        String name = repo.repo().replaceAll("[^A-Za-z0-9._-]+", "__");
        String branch = repo.branch() == null ? "" : "@" + repo.branch().replaceAll("[^A-Za-z0-9._-]+", "_");
        return "repo-" + name + branch;
    }
}
