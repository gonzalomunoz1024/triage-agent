package com.triage.agent.project.domain;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What the person saves as a project: a name and what to pick in the prompt box. It comes from the
 * page as it is; {@link #checked()} makes it into what is kept, or says in words what to change.
 *
 * @param repos    the repositories, each by its folder in the workspace
 * @param clusters the cluster logins
 * @param skills   skill ids, at most as many as the prompt box takes
 * @param agent    the agent to answer with; null for the one the page would pick anyway
 */
public record ProjectDraft(String name, List<ProjectRepo> repos, List<ProjectCluster> clusters, List<String> skills,
        String agent) {

    public static final int MAX_NAME_CHARS = 80;
    public static final int MAX_REPOS = 50;
    public static final int MAX_CLUSTERS = 20;
    /** The prompt box takes this many skills on one message. */
    public static final int MAX_SKILLS = 5;
    /** For a branch, a context, a cluster's name, a folder name or a skill id. */
    public static final int MAX_TEXT_CHARS = 200;
    /** For a URL: an origin or a cluster's server. */
    public static final int MAX_URL_CHARS = 500;

    private static final Pattern AGENT = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");

    public ProjectDraft {
        repos = repos == null ? List.of() : List.copyOf(repos.stream().filter(repo -> repo != null).toList());
        clusters = clusters == null ? List.of() : List.copyOf(clusters.stream().filter(cluster -> cluster != null).toList());
        skills = skills == null ? List.of() : List.copyOf(skills.stream().filter(skill -> skill != null).toList());
    }

    /**
     * The draft as it is kept: text trimmed, empty optional parts left out, credentials taken out of
     * origins, and a repository, cluster or skill named twice kept once, where it came first.
     *
     * @throws IllegalArgumentException in words for the person, when something has to change first
     */
    public ProjectDraft checked() {
        String cleanName = name == null ? "" : name.strip();
        if (cleanName.isEmpty()) {
            throw new IllegalArgumentException("Give the project a name.");
        }
        if (cleanName.length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException("A project's name can be at most " + MAX_NAME_CHARS
                    + " characters. Pick a shorter one.");
        }
        if (CONTROL.matcher(cleanName).find()) {
            throw new IllegalArgumentException("A project's name has to be on one line.");
        }

        Map<String, ProjectRepo> byName = new LinkedHashMap<>();
        for (ProjectRepo repo : repos) {
            ProjectRepo clean = checked(repo);
            byName.putIfAbsent(clean.name(), clean);
        }
        Map<String, ProjectCluster> byServer = new LinkedHashMap<>();
        for (ProjectCluster cluster : clusters) {
            ProjectCluster clean = checked(cluster);
            // two logins to the same cluster are one cluster to pick
            byServer.putIfAbsent(clean.server() != null ? "server " + clean.server() : "context " + clean.context(), clean);
        }
        Set<String> skillIds = new LinkedHashSet<>();
        for (String skill : skills) {
            String id = skill.strip();
            if (!id.isEmpty()) {
                skillIds.add(text(id, MAX_TEXT_CHARS, "A skill's id"));
            }
        }

        if (byName.isEmpty() && byServer.isEmpty()) {
            throw new IllegalArgumentException("Pick at least one repository or cluster for the project.");
        }
        if (byName.size() > MAX_REPOS) {
            throw new IllegalArgumentException("A project can hold at most " + MAX_REPOS + " repositories. This one has "
                    + byName.size() + ": leave some out.");
        }
        if (byServer.size() > MAX_CLUSTERS) {
            throw new IllegalArgumentException("A project can hold at most " + MAX_CLUSTERS + " clusters. This one has "
                    + byServer.size() + ": leave some out.");
        }
        if (skillIds.size() > MAX_SKILLS) {
            throw new IllegalArgumentException("A project can hold at most " + MAX_SKILLS
                    + " skills, as many as the prompt box takes. Leave some out.");
        }

        String cleanAgent = agent == null || agent.isBlank() ? null : agent.strip();
        if (cleanAgent != null && !AGENT.matcher(cleanAgent).matches()) {
            throw new IllegalArgumentException("There is no agent called " + shortened(cleanAgent)
                    + ". Pick one from the list, or none.");
        }
        return new ProjectDraft(cleanName, new ArrayList<>(byName.values()), new ArrayList<>(byServer.values()),
                new ArrayList<>(skillIds), cleanAgent);
    }

    private static ProjectRepo checked(ProjectRepo repo) {
        String folder = repo.name() == null ? "" : repo.name().strip();
        if (folder.isEmpty()) {
            throw new IllegalArgumentException("A repository in the project has no name. Pick it again.");
        }
        if (folder.equals(".") || folder.equals("..") || folder.contains("/") || folder.contains("\\")
                || CONTROL.matcher(folder).find()) {
            throw new IllegalArgumentException(shortened(folder) + " is not the name of a folder in the workspace. "
                    + "Pick the repository again.");
        }
        text(folder, MAX_TEXT_CHARS, "A repository's name");
        String origin = optional(repo.origin(), MAX_URL_CHARS, "Where " + folder + " was cloned from");
        String branch = optional(repo.branch(), MAX_TEXT_CHARS, "The branch of " + folder);
        return new ProjectRepo(folder, origin == null ? null : withoutCredentials(origin), branch);
    }

    private static ProjectCluster checked(ProjectCluster cluster) {
        String context = optional(cluster.context(), MAX_TEXT_CHARS, "A cluster login's name");
        if (context == null) {
            throw new IllegalArgumentException("A cluster in the project has no login. Pick it again.");
        }
        String server = optional(cluster.server(), MAX_URL_CHARS, "The address of " + context);
        String label = optional(cluster.name(), MAX_TEXT_CHARS, "The name of " + context);
        return new ProjectCluster(server == null ? null : withoutCredentials(server), context,
                label == null ? context : label);
    }

    /**
     * The URL without a password or token in it. An {@code https://user:token@host/...} origin keeps
     * {@code https://host/...}; for ssh the user stays, as {@code git@host:owner/repo} names who
     * connects and holds no secret, and only a password after it goes.
     */
    public static String withoutCredentials(String url) {
        int scheme = url.indexOf("://");
        int start = scheme < 0 ? 0 : scheme + 3;
        int end = url.length();
        for (char stop : new char[] { '/', '?', '#' }) {
            int at = url.indexOf(stop, start);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        int at = url.lastIndexOf('@', end - 1);
        if (at < start) {
            return url;
        }
        String userInfo = url.substring(start, at);
        boolean web = scheme > 0 && url.substring(0, scheme).toLowerCase(Locale.ROOT).startsWith("http");
        if (!web) {
            int colon = userInfo.indexOf(':');
            if (scheme < 0 && colon < 0) {
                // git@host:owner/repo: nothing secret in it
                return url;
            }
            String user = colon < 0 ? userInfo : userInfo.substring(0, colon);
            return url.substring(0, start) + (user.isEmpty() ? "" : user + "@") + url.substring(at + 1);
        }
        // over https whatever comes before the @ is a credential, a token as much as a password
        return url.substring(0, start) + url.substring(at + 1);
    }

    private static String optional(String value, int max, String what) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return text(value.strip(), max, what);
    }

    private static String text(String value, int max, String what) {
        if (value.length() > max) {
            throw new IllegalArgumentException(what + " is longer than " + max + " characters. Pick it again.");
        }
        if (CONTROL.matcher(value).find()) {
            throw new IllegalArgumentException(what + " has to be on one line.");
        }
        return value;
    }

    private static String shortened(String value) {
        return value.length() <= 40 ? value : value.substring(0, 39) + "…";
    }
}
