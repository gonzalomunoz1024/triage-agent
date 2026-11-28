package com.triage.agent.workspace.domain;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a repository comes from, read from what a person or a model typed.
 *
 * @param host     the server it is cloned from, lower case, with a port when one was given;
 *                 {@link #LOCAL} for a folder on this machine; null for a bare name
 * @param path     the repository's path on that server without {@code .git}, for example
 *                 {@code acme/checkout}; null for a bare name
 * @param name     the folder it gets in the workspace: the last part of the path
 * @param cloneUrl what is handed to {@code git clone}; null for a bare name
 */
public record RepoRef(String host, String path, String name, String cloneUrl) {

    public static final String LOCAL = "local";
    public static final String DEFAULT_BASE = "https://github.com";

    static final int MAX_CHARS = 500;

    private static final String FOLDER = "[A-Za-z0-9_][A-Za-z0-9._-]*";
    /** One part of a path on a server; some servers start a personal area with a tilde. */
    private static final String SEGMENT = "[A-Za-z0-9_~][A-Za-z0-9._~-]*";
    private static final String PATH = SEGMENT + "(?:/" + SEGMENT + ")*";
    private static final String HOST = "[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?";

    private static final Pattern NAME = Pattern.compile(FOLDER);
    private static final Pattern SHORTHAND = Pattern.compile(FOLDER + "(?:/" + FOLDER + ")+");
    private static final Pattern BARE_HOST = Pattern.compile(HOST + "(?::\\d{1,5})?");
    private static final Pattern URL = Pattern
            .compile("(?i)(https|ssh)://(?:([^@/\\s]*)@)?(" + HOST + ")(?::(\\d{1,5}))?/(" + PATH + ")/?");
    private static final Pattern SCP = Pattern.compile("(?:([A-Za-z0-9._-]+)@)?(" + HOST + "):(" + PATH + ")/?");
    private static final Pattern FILE = Pattern.compile("(?i)file://(/[^\\s]*)");
    private static final Pattern BASE_URL = Pattern.compile("(?i)(https|ssh)://(?:[A-Za-z0-9._-]+@)?" + HOST + "(?::\\d{1,5})?(?:/" + PATH + ")?/?");
    private static final Pattern BASE_SCP = Pattern.compile("(?:[A-Za-z0-9._-]+@)?" + HOST + ":?(?:" + PATH + "/?)?");

    /** True when only a name was given, which can only mean a repository already in the workspace. */
    public boolean bare() {
        return cloneUrl == null;
    }

    /** Host and path, lower case: two references to the same repository compare equal on it. */
    public String identity() {
        return bare() ? null : (host + "/" + path).toLowerCase(Locale.ROOT);
    }

    /**
     * @param text what was typed: a clone URL ({@code https://}, {@code ssh://} or
     *             {@code git@host:path}), {@code owner/name}, or the name of a repository already
     *             in the workspace
     * @param base where {@code owner/name} is cloned from, such as {@code https://github.com} or
     *             {@code git@github.example.com}; null or blank for {@link #DEFAULT_BASE}
     * @throws IllegalArgumentException with a sentence the person can act on
     */
    public static RepoRef parse(String text, String base) {
        String value = text == null ? "" : text.strip();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Name a repository: its clone URL, owner/name, or the name of one "
                    + "already in the workspace.");
        }
        if (value.length() > MAX_CHARS || value.chars().anyMatch(c -> c <= ' ' || c == 0x7f)) {
            throw new IllegalArgumentException("That does not look like a repository: it is too long or has spaces in it.");
        }
        if (value.startsWith("-")) {
            throw new IllegalArgumentException("A repository cannot start with a dash.");
        }
        if (value.contains("..")) {
            throw new IllegalArgumentException("A repository cannot contain \"..\".");
        }

        Matcher url = URL.matcher(value);
        if (url.matches()) {
            String scheme = url.group(1).toLowerCase(Locale.ROOT);
            String user = url.group(2);
            if (user != null && (scheme.equals("https") || user.contains(":"))) {
                throw new IllegalArgumentException("Leave the user name and password out of the URL. git uses the "
                        + "login it already has for " + url.group(3) + ".");
            }
            String host = url.group(3).toLowerCase(Locale.ROOT) + (url.group(4) == null ? "" : ":" + url.group(4));
            return of(host, url.group(5), trimSlash(value));
        }
        Matcher file = FILE.matcher(value);
        if (file.matches()) {
            return of(LOCAL, file.group(1), trimSlash(value));
        }
        if (value.contains("://")) {
            throw new IllegalArgumentException("Only https:// and ssh:// clone URLs are supported.");
        }
        Matcher scp = SCP.matcher(value);
        if (scp.matches()) {
            return of(scp.group(2).toLowerCase(Locale.ROOT), scp.group(3), trimSlash(value));
        }
        if (SHORTHAND.matcher(value).matches()) {
            String path = stripGit(value);
            return of(hostOf(base), path, cloneUrl(base, path));
        }
        if (NAME.matcher(value).matches()) {
            return new RepoRef(null, null, checkedName(stripGit(value)), null);
        }
        throw new IllegalArgumentException("That does not look like a repository. Give its clone URL, owner/name, "
                + "or the name of one already in the workspace.");
    }

    /** True when {@code base} can be used to turn {@code owner/name} into a clone URL. */
    public static boolean validBase(String base) {
        String value = base == null ? "" : base.strip();
        return !value.isEmpty() && !value.startsWith("-") && !value.contains("..")
                && (BASE_URL.matcher(value).matches() || (!value.contains("://") && BASE_SCP.matcher(value).matches()));
    }

    /**
     * Reads the origin of a repository that is already cloned. Unlike {@link #parse}, it accepts a
     * URL with a user name in it, because that is what the person's own git config may hold.
     *
     * @return null when the origin is not a URL this app understands
     */
    public static RepoRef ofOrigin(String originUrl) {
        String value = originUrl == null ? "" : originUrl.strip();
        if (value.isEmpty()) {
            return null;
        }
        if (value.startsWith("/")) {
            return quiet(LOCAL, value, value);
        }
        Matcher anyUrl = Pattern.compile("(?i)([a-z][a-z0-9+.-]*)://(?:[^@/\\s]*@)?([^/:\\s]+)(?::(\\d{1,5}))?/(.+?)/?").matcher(value);
        if (anyUrl.matches()) {
            if (anyUrl.group(1).equalsIgnoreCase("file")) {
                return quiet(LOCAL, "/" + anyUrl.group(4), value);
            }
            String host = anyUrl.group(2).toLowerCase(Locale.ROOT) + (anyUrl.group(3) == null ? "" : ":" + anyUrl.group(3));
            return quiet(host, anyUrl.group(4), value);
        }
        Matcher file = FILE.matcher(value);
        if (file.matches()) {
            return quiet(LOCAL, file.group(1), value);
        }
        Matcher scp = SCP.matcher(value);
        if (scp.matches()) {
            return quiet(scp.group(2).toLowerCase(Locale.ROOT), scp.group(3), value);
        }
        return null;
    }

    /** The URL with any user name and password taken out, safe to show and to log. */
    public static String withoutCredentials(String url) {
        return url == null ? null : url.replaceFirst("(?i)^([a-z][a-z0-9+.-]*://)[^@/\\s]*@", "$1");
    }

    private static RepoRef quiet(String host, String path, String cloneUrl) {
        try {
            return of(host, path, cloneUrl);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static RepoRef of(String host, String rawPath, String cloneUrl) {
        String path = stripGit(trimSlash(rawPath));
        return new RepoRef(host, path, checkedName(lastSegment(path)), cloneUrl);
    }

    private static String checkedName(String name) {
        if (!NAME.matcher(name).matches() || name.length() > 100) {
            throw new IllegalArgumentException("\"" + name + "\" cannot be used as a folder name for a repository.");
        }
        return name;
    }

    private static String hostOf(String base) {
        String value = usableBase(base);
        Matcher url = Pattern.compile("(?i)[a-z]+://(?:[^@/]*@)?([^/:]+)(?::(\\d+))?.*").matcher(value);
        if (url.matches()) {
            return url.group(1).toLowerCase(Locale.ROOT) + (url.group(2) == null ? "" : ":" + url.group(2));
        }
        String host = value.replaceFirst("^[^@]*@", "");
        int colon = host.indexOf(':');
        return (colon < 0 ? host : host.substring(0, colon)).toLowerCase(Locale.ROOT);
    }

    private static String cloneUrl(String base, String path) {
        String value = usableBase(base);
        if (value.contains("://")) {
            return trimSlash(value) + "/" + path + ".git";
        }
        // git@host or git@host:prefix
        String trimmed = trimSlash(value);
        if (!trimmed.contains(":")) {
            return trimmed + ":" + path + ".git";
        }
        return (trimmed.endsWith(":") ? trimmed : trimmed + "/") + path + ".git";
    }

    private static String usableBase(String base) {
        if (!validBase(base)) {
            return DEFAULT_BASE;
        }
        String value = base.strip();
        // a host by itself means https
        return BARE_HOST.matcher(value).matches() ? "https://" + value : value;
    }

    private static String lastSegment(String path) {
        String trimmed = stripGit(trimSlash(path));
        return trimmed.substring(trimmed.lastIndexOf('/') + 1);
    }

    private static String stripGit(String value) {
        return value.length() > 4 && value.toLowerCase(Locale.ROOT).endsWith(".git") ? value.substring(0, value.length() - 4) : value;
    }

    private static String trimSlash(String value) {
        String result = value;
        while (result.length() > 1 && result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
