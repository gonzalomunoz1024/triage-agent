package com.triage.agent.devin.config;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Everything the Devin flow needs to know about the user's Devin organization. Values come from
 * {@code application.yml}, from environment variables ({@code TRIAGE_DEVIN_BASE_URL},
 * {@code TRIAGE_DEVIN_ORG_ID}, ...), or from the optional file {@code ~/.triage-agent/devin.properties},
 * which is the recommended place on a Mac. Secrets are never written anywhere by the app.
 *
 * @param baseUrl        the Devin API root, without the trailing {@code /v3}. Either Devin's public API or a
 *                       company gateway that proxies it
 * @param orgId          the organization id that is part of every v3 path (trimmed before use)
 * @param token          a static bearer token (service user or personal), used when OAuth is not configured
 * @param oauth          a client-credentials token endpoint, preferred over the static token when set
 * @param requestTimeout how long one call to Devin may take
 * @param git            how repositories that Devin cannot see are fetched on this Mac
 * @param evidence       limits on what is gathered and uploaded
 * @param poll           how often a running session is checked
 * @param tags           tags added to every session this app starts
 * @param maxAcuLimit    default spending cap for one session, 0 for Devin's own default
 */
@ConfigurationProperties(prefix = "triage.devin")
public record DevinProperties(
        String baseUrl,
        String orgId,
        String token,
        OAuth oauth,
        Duration requestTimeout,
        Git git,
        Evidence evidence,
        Poll poll,
        List<String> tags,
        int maxAcuLimit) {

    public DevinProperties {
        baseUrl = trimSlash(blankToNull(baseUrl));
        orgId = blankToNull(orgId);
        token = blankToNull(token);
        oauth = oauth == null ? new OAuth(null, null, null, null) : oauth;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(30) : requestTimeout;
        git = git == null ? new Git(null, null) : git;
        evidence = evidence == null ? new Evidence(0, 0, 0, 0, 0) : evidence;
        poll = poll == null ? new Poll(null, null, 0) : poll;
        tags = tags == null ? List.of("triage-agent") : List.copyOf(tags);
        maxAcuLimit = Math.max(0, maxAcuLimit);
    }

    /** Both the API root and the organization are known, and there is some way to authenticate. */
    public boolean configured() {
        return baseUrl != null && orgId != null && (token != null || oauth.configured());
    }

    /** What is missing, in words the user can act on, or null. */
    public String missing() {
        if (baseUrl == null) {
            return "Set triage.devin.base-url (the Devin API root, or your company's gateway in front of it).";
        }
        if (orgId == null) {
            return "Set triage.devin.org-id (your Devin organization id).";
        }
        if (token == null && !oauth.configured()) {
            return "Set either triage.devin.oauth.* (client credentials) or triage.devin.token.";
        }
        return null;
    }

    /**
     * @param tokenUrl     the OAuth2 token endpoint
     * @param clientId     the client id
     * @param clientSecret the client secret
     * @param scope        optional scope
     */
    public record OAuth(String tokenUrl, String clientId, String clientSecret, String scope) {
        public OAuth {
            tokenUrl = blankToNull(tokenUrl);
            clientId = blankToNull(clientId);
            clientSecret = blankToNull(clientSecret);
            scope = blankToNull(scope);
        }

        public boolean configured() {
            return tokenUrl != null && clientId != null && clientSecret != null;
        }
    }

    /**
     * @param baseUrl where {@code owner/repo} is cloned from, for example https://github.com or a GitHub
     *                Enterprise host. The user's own git credentials are used
     * @param timeout how long one clone may take
     */
    public record Git(String baseUrl, Duration timeout) {
        public Git {
            baseUrl = trimSlash(baseUrl == null || baseUrl.isBlank() ? "https://github.com" : baseUrl.trim());
            timeout = timeout == null ? Duration.ofMinutes(3) : timeout;
        }
    }

    /**
     * @param logTailLines     lines of log kept per container
     * @param maxCommandChars  characters kept from one command's output
     * @param maxPods          pods whose logs and descriptions are collected
     * @param maxRepoMegabytes largest repository archive that is uploaded
     * @param maxFileKilobytes largest single file put in a repository archive
     */
    public record Evidence(int logTailLines, int maxCommandChars, int maxPods, int maxRepoMegabytes,
            int maxFileKilobytes) {
        public Evidence {
            logTailLines = logTailLines <= 0 ? 1000 : Math.min(logTailLines, 2000);
            maxCommandChars = maxCommandChars <= 0 ? 400_000 : maxCommandChars;
            maxPods = maxPods <= 0 ? 5 : maxPods;
            maxRepoMegabytes = maxRepoMegabytes <= 0 ? 40 : maxRepoMegabytes;
            maxFileKilobytes = maxFileKilobytes <= 0 ? 1024 : maxFileKilobytes;
        }
    }

    /**
     * @param first          wait before the first check
     * @param max            longest wait between two checks
     * @param maxFailures    consecutive failed checks after which the triage says Devin is unreachable
     */
    public record Poll(Duration first, Duration max, int maxFailures) {
        public Poll {
            first = first == null ? Duration.ofSeconds(5) : first;
            max = max == null ? Duration.ofSeconds(30) : max;
            maxFailures = maxFailures <= 0 ? 6 : maxFailures;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String trimSlash(String value) {
        if (value == null) {
            return null;
        }
        String result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
