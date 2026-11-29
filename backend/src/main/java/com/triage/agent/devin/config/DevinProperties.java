package com.triage.agent.devin.config;

import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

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
 * @param mode           the Devin mode sessions start in ({@code devin_mode}); null for Devin's own default
 * @param attachments    {@code auto}: upload files and fall back to sending evidence as messages when the
 *                       connection does not allow uploads; {@code off}: never upload, always send messages
 * @param caFile         a PEM file with extra certificate authorities to trust when calling Devin and the
 *                       token endpoint, for a company gateway whose certificate Java does not know. When
 *                       unset, {@code NODE_EXTRA_CA_CERTS} and then {@code SSL_CERT_FILE} are used if set
 * @param review         when the evidence must be looked at before it leaves this Mac
 * @param commands       what Devin may ask this Mac to run after a triage started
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
        int maxAcuLimit,
        String mode,
        String attachments,
        String caFile,
        Review review,
        Commands commands) {

    public static final String ATTACHMENTS_AUTO = "auto";
    public static final String ATTACHMENTS_OFF = "off";

    @ConstructorBinding
    public DevinProperties {
        baseUrl = trimSlash(blankToNull(baseUrl));
        orgId = blankToNull(orgId);
        token = blankToNull(token);
        oauth = oauth == null ? new OAuth(null, null, null, null) : oauth;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(30) : requestTimeout;
        git = git == null ? new Git(null, null) : git;
        evidence = evidence == null ? new Evidence(0, 0, 0, 0, 0, null, 0, 0, 0, null) : evidence;
        poll = poll == null ? new Poll(null, null, 0) : poll;
        tags = tags == null ? List.of("triage-agent") : List.copyOf(tags);
        maxAcuLimit = Math.max(0, maxAcuLimit);
        mode = blankToNull(mode);
        attachments = ATTACHMENTS_OFF.equalsIgnoreCase(blankToNull(attachments)) ? ATTACHMENTS_OFF : ATTACHMENTS_AUTO;
        caFile = blankToNull(caFile);
        review = review == null ? new Review(null) : review;
        commands = commands == null ? new Commands(null, null) : commands;
    }

    /** With the settings for commands left as they are when nothing sets them. */
    public DevinProperties(String baseUrl, String orgId, String token, OAuth oauth, Duration requestTimeout, Git git,
            Evidence evidence, Poll poll, List<String> tags, int maxAcuLimit, String mode, String attachments,
            String caFile, Review review) {
        this(baseUrl, orgId, token, oauth, requestTimeout, git, evidence, poll, tags, maxAcuLimit, mode, attachments,
                caFile, review, null);
    }

    /** The settings without the secrets, so that logging this object can never leak one. */
    @Override
    public String toString() {
        return "DevinProperties[baseUrl=" + baseUrl + ", orgId=" + orgId + ", token=" + (token == null ? "unset" : "set")
                + ", oauth=" + oauth + ", attachments=" + attachments + ", mode=" + mode + "]";
    }

    public boolean uploadsAllowed() {
        return !ATTACHMENTS_OFF.equals(attachments);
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

        @Override
        public String toString() {
            return "OAuth[tokenUrl=" + tokenUrl + ", clientId=" + (clientId == null ? "unset" : "set")
                    + ", clientSecret=" + (clientSecret == null ? "unset" : "set") + ", scope=" + scope + "]";
        }
    }

    /**
     * @param baseUrl where {@code owner/repo} is cloned from, for example https://github.com or
     *                git@github.example.com. Null: wherever the repository workspace clones from. The
     *                user's own git credentials are used
     * @param timeout how long one clone may take
     */
    public record Git(String baseUrl, Duration timeout) {
        public Git {
            baseUrl = trimSlash(blankToNull(baseUrl));
            timeout = timeout == null ? Duration.ofMinutes(3) : timeout;
        }
    }

    /**
     * @param logTailLines       lines of log kept per container
     * @param maxCommandChars    characters kept from one command's output
     * @param maxPods            pods looked at closely per workload
     * @param maxRepoMegabytes   most text taken from one repository
     * @param maxFileKilobytes   largest single file put in a repository archive
     * @param configMaps         also read the config maps a workload refers to (default true)
     * @param maxUploadMegabytes largest single upload; a bigger repository archive is split into parts.
     *                           Company gateways often stop a request at 10 MB
     * @param inlineMaxChars     most evidence sent as messages when uploads are not possible
     * @param inlineChunkChars   the most characters in one message to Devin: evidence sent as messages is
     *                           packed to it, and any other message longer than it goes in parts. Devin
     *                           refuses a message of 30,000 characters or more, so the default is 25,000
     * @param redactPatterns     regular expressions for anything else that must not leave this Mac, such as
     *                           customer or account numbers; every match is replaced with [redacted]
     */
    public record Evidence(int logTailLines, int maxCommandChars, int maxPods, int maxRepoMegabytes,
            int maxFileKilobytes, Boolean configMaps, int maxUploadMegabytes, int inlineMaxChars,
            int inlineChunkChars, List<String> redactPatterns) {
        public Evidence {
            logTailLines = logTailLines <= 0 ? 1000 : Math.min(logTailLines, 2000);
            maxCommandChars = maxCommandChars <= 0 ? 400_000 : maxCommandChars;
            maxPods = maxPods <= 0 ? 5 : maxPods;
            maxRepoMegabytes = maxRepoMegabytes <= 0 ? 40 : maxRepoMegabytes;
            maxFileKilobytes = maxFileKilobytes <= 0 ? 1024 : maxFileKilobytes;
            configMaps = configMaps == null ? Boolean.TRUE : configMaps;
            maxUploadMegabytes = maxUploadMegabytes <= 0 ? 8 : maxUploadMegabytes;
            inlineMaxChars = inlineMaxChars <= 0 ? 300_000 : inlineMaxChars;
            inlineChunkChars = inlineChunkChars <= 0 ? 25_000 : Math.max(2_000, inlineChunkChars);
            redactPatterns = redactPatterns == null ? List.of()
                    : redactPatterns.stream().filter(pattern -> pattern != null && !pattern.isBlank()).toList();
            for (String pattern : redactPatterns) {
                try {
                    Pattern.compile(pattern);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("triage.devin.evidence.redact-patterns has a pattern that is "
                            + "not a valid regular expression: " + pattern + " (" + e.getDescription() + ")");
                }
            }
        }

        public long maxUploadBytes() {
            return maxUploadMegabytes * 1024L * 1024L;
        }
    }

    /**
     * @param alwaysFor a regular expression; when the oc context or the namespace matches it, the evidence
     *                  always stops for review and follow-up commands always ask. The default matches
     *                  production names (prod, prd) but not nonprod or preprod. Set to {@code off} to disable
     */
    public record Review(String alwaysFor) {

        public static final String PRODUCTION = "(?i)(?<!non)(?<!non[-_.])(?<!pre)(?<!pre[-_.])(?:prod(?:uction)?|prd)(?![a-z])";

        public Review {
            alwaysFor = alwaysFor == null || alwaysFor.isBlank() ? PRODUCTION : alwaysFor.trim();
            if (!"off".equalsIgnoreCase(alwaysFor)) {
                try {
                    Pattern.compile(alwaysFor);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("triage.devin.review.always-for is not a valid regular "
                            + "expression: " + e.getDescription());
                }
            }
        }

        /** The pattern, or null when the check is switched off. */
        public Pattern pattern() {
            return "off".equalsIgnoreCase(alwaysFor) ? null : Pattern.compile(alwaysFor);
        }
    }

    /**
     * What Devin may ask this Mac to run. Read-only oc commands are always part of it when a triage
     * has a cluster; this is about everything else.
     *
     * @param shell   {@code on} (the default): any other command line Devin asks for can run in a shell
     *                on this Mac, in the repository workspace, once the user approves it. {@code off}:
     *                such a line is answered with "not run", and Devin is not offered it
     * @param timeout how long one such command may run before it is stopped
     */
    public record Commands(String shell, Duration timeout) {

        public static final String ON = "on";
        public static final String OFF = "off";
        static final Duration LONGEST = Duration.ofMinutes(10);

        public Commands {
            String value = shell == null ? "" : shell.trim().toLowerCase(java.util.Locale.ROOT);
            // YAML reads a bare off as false
            shell = value.equals(OFF) || value.equals("false") || value.equals("no") ? OFF : ON;
            timeout = timeout == null || timeout.isZero() || timeout.isNegative() ? Duration.ofSeconds(60)
                    : timeout.compareTo(LONGEST) > 0 ? LONGEST : timeout;
        }

        public boolean shellAllowed() {
            return ON.equals(shell);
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
