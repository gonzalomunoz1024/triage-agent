package com.triage.agent.workspace.domain;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.triage.agent.workspace.domain.PullRequestPlan.HostKind;

/**
 * Works out where a pull request is created in a browser, from nothing but the repository's origin
 * and the two branch names. The app calls no hosting API and holds no token: it hands the person
 * an address, and their own browser session does the rest.
 */
public final class PullRequestAddress {

    /** Browsers and servers take more, but not reliably. Past this the description is left out. */
    public static final int MAX_CHARS = 6_000;

    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?");
    private static final Pattern HTTP = Pattern.compile("(?i)^(https?)://.*");
    /** An address the server printed after a push, on one of the lines git marks as coming from it. */
    private static final Pattern PRINTED = Pattern.compile("(?im)^remote:\\s.*$");

    private PullRequestAddress() {
    }

    /**
     * The server's name as a person would say it: without the port ssh uses.
     *
     * @return null for a folder on this machine, and for an origin the app cannot read
     */
    public static String host(String originUrl) {
        RepoRef origin = RepoRef.ofOrigin(originUrl);
        if (origin == null || origin.host() == null || RepoRef.LOCAL.equals(origin.host())) {
            return null;
        }
        String host = origin.host();
        boolean http = HTTP.matcher(originUrl.strip()).matches();
        int colon = host.indexOf(':');
        String name = colon < 0 ? host : host.substring(0, colon);
        if (!HOST.matcher(name).matches()) {
            return null;
        }
        // a port in an https address is where the pages are too; a port in an ssh address is not
        return http ? host : name;
    }

    /**
     * The repository's page on its server, {@code https://host/owner/repo}, worked out from an
     * origin written as {@code https://host/owner/repo.git}, {@code git@host:owner/repo.git} or
     * {@code ssh://git@host:port/owner/repo.git}. A user name in the origin is never carried over.
     *
     * @return null for a folder on this machine, and for an origin the app cannot read
     */
    public static String web(String originUrl) {
        String host = host(originUrl);
        RepoRef origin = RepoRef.ofOrigin(originUrl);
        if (host == null || origin == null || origin.path() == null || origin.path().isBlank()) {
            return null;
        }
        Matcher http = HTTP.matcher(originUrl.strip());
        String scheme = http.matches() ? http.group(1).toLowerCase(Locale.ROOT) : "https";
        return scheme + "://" + host + "/" + inPath(origin.path());
    }

    /**
     * Which kind of server this is, read from what it printed after a push. GitHub, GitLab and
     * Bitbucket each end a push of a new branch with a line that says where to open the request,
     * and a server of a firm's own says it the same way under any name.
     *
     * @param printed what git wrote during the push
     * @return {@link HostKind#UNKNOWN} when the server said nothing of the sort
     */
    public static HostKind kindPrinted(String printed) {
        StringBuilder said = new StringBuilder();
        Matcher lines = PRINTED.matcher(printed == null ? "" : printed);
        while (lines.find()) {
            said.append(lines.group()).append('\n');
        }
        String text = said.toString().toLowerCase(Locale.ROOT);
        if (text.contains("/-/merge_requests/new") || text.contains("/merge_requests/new")
                || text.contains("to create a merge request")) {
            return HostKind.GITLAB;
        }
        if (text.contains("/pull-requests/new") || text.contains("create pull request for")) {
            return HostKind.BITBUCKET;
        }
        if (text.contains("/pull/new/") || text.contains("on github by visiting")) {
            return HostKind.GITHUB;
        }
        return HostKind.UNKNOWN;
    }

    /**
     * Which kind of server this is, by its name alone, for when it never said. A name with gitlab
     * or bitbucket in it is one of those; anything else is taken for GitHub, which is also what a
     * firm's own GitHub looks like from outside.
     *
     * @param host as {@link #host} gives it; null gives {@link HostKind#UNKNOWN}
     */
    public static HostKind kindByName(String host) {
        if (host == null || host.isBlank()) {
            return HostKind.UNKNOWN;
        }
        String name = host.toLowerCase(Locale.ROOT);
        return name.contains("gitlab") ? HostKind.GITLAB : name.contains("bitbucket") ? HostKind.BITBUCKET : HostKind.GITHUB;
    }

    /**
     * The address where a pull request from {@code branch} into {@code base} is created, filled in
     * with a title and a description where the server takes them. When it would be longer than
     * {@link #MAX_CHARS}, the description is left out, and after that the title.
     *
     * @param web   the repository's page, as {@link #web} gives it
     * @param title may be null
     * @param description may be null
     * @return null when the kind or the page is not known, or a branch is missing
     */
    public static String create(HostKind kind, String web, String base, String branch, String title, String description) {
        if (kind == null || kind == HostKind.UNKNOWN || web == null || blank(base) || blank(branch)) {
            return null;
        }
        String full = shaped(kind, web, base, branch, title, description);
        if (full.length() <= MAX_CHARS) {
            return full;
        }
        String shorter = shaped(kind, web, base, branch, title, null);
        return shorter.length() <= MAX_CHARS ? shorter : shaped(kind, web, base, branch, null, null);
    }

    private static String shaped(HostKind kind, String web, String base, String branch, String title, String description) {
        StringBuilder url = new StringBuilder(web);
        switch (kind) {
            case GITLAB -> {
                url.append("/-/merge_requests/new?merge_request%5Bsource_branch%5D=").append(inQuery(branch))
                        .append("&merge_request%5Btarget_branch%5D=").append(inQuery(base));
                if (!blank(title)) {
                    url.append("&merge_request%5Btitle%5D=").append(inQuery(title));
                }
                if (!blank(description)) {
                    url.append("&merge_request%5Bdescription%5D=").append(inQuery(description));
                }
            }
            // Bitbucket's page takes the two branches and nothing else
            case BITBUCKET -> url.append("/pull-requests/new?source=").append(inQuery(branch))
                    .append("&dest=").append(inQuery(base));
            default -> {
                // a branch name keeps its slashes here: that is how the server reads this path
                url.append("/compare/").append(inPath(base)).append("...").append(inPath(branch)).append("?expand=1");
                if (!blank(title)) {
                    url.append("&title=").append(inQuery(title));
                }
                if (!blank(description)) {
                    url.append("&body=").append(inQuery(description));
                }
            }
        }
        return url.toString();
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    /** Percent-encodes everything but letters, digits, {@code - . _ ~} and the slashes between parts. */
    static String inPath(String text) {
        return encoded(text, true);
    }

    /** Percent-encodes everything but letters, digits and {@code - . _ ~}; a space is {@code %20}. */
    static String inQuery(String text) {
        return encoded(text, false);
    }

    private static String encoded(String text, boolean keepSlash) {
        StringBuilder out = new StringBuilder(text.length() + 16);
        for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            boolean plain = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~' || (keepSlash && c == '/');
            if (plain) {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }
}
