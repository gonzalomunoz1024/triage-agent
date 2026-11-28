package com.triage.agent.cluster.domain;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-effort masking of credentials in command output before it is shown to a model.
 * It catches the common shapes (OpenShift tokens, bearer headers, JWTs, private keys, passwords in
 * URLs, and password-like settings); it cannot recognise every secret, which is why
 * {@link OcPolicy} refuses to read secrets at all.
 *
 * <p>Settings are matched by shape (an assignment, a quoted key, a key at the start of a line)
 * rather than by the word alone, so a log line such as "failed to refresh token: timeout" keeps
 * its meaning.
 */
public final class OutputRedactor {

    static final String MASK = "[redacted]";

    private static final String SENSITIVE = "(?:password|passwd|token|api[_-]?key|client[_-]?secret|access[_-]?key|"
            + "secret[_-]?key|private[_-]?key|credentials?)";

    private static final Pattern PRIVATE_KEY = Pattern.compile(
            "-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----", Pattern.DOTALL);
    private static final Pattern OPENSHIFT_TOKEN = Pattern.compile("sha256~[A-Za-z0-9_-]{16,}");
    private static final Pattern BEARER = Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{16,}");
    private static final Pattern JWT = Pattern
            .compile("\\beyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
    /** {@code scheme://user:password@host}. */
    private static final Pattern URL_PASSWORD = Pattern.compile("(://[^/\\s:@]+:)([^@\\s/]+)(@)");

    /** A container env entry in YAML: the name on one line, the value on the next. */
    private static final Pattern YAML_ENV = Pattern.compile(
            "(?im)^([ \\t]*-?[ \\t]*name:[ \\t]*[\"']?[\\w.-]*" + SENSITIVE
                    + "[\\w.-]*[\"']?[ \\t]*\\r?\\n[ \\t]*value:[ \\t]*)(.+)$");
    /** The same entry in JSON. */
    private static final Pattern JSON_ENV = Pattern.compile(
            "(?i)(\"name\"\\s*:\\s*\"[^\"]*" + SENSITIVE + "[^\"]*\"\\s*,\\s*\"value\"\\s*:\\s*\")([^\"]*)(\")");

    /** {@code DB_PASSWORD=hunter2}, {@code --token=abc}: an assignment with no spaces. */
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "(?i)(\\b[\\w.-]*" + SENSITIVE + "=[\"']?)([^\\s\"',;&}]{4,})");
    /** {@code "apiKey": "abc"} anywhere on a line. */
    private static final Pattern QUOTED_KEY = Pattern.compile(
            "(?i)(\"[\\w.-]*" + SENSITIVE + "\"\\s*:\\s*\")([^\"]+)(\")");
    /** {@code   client-secret: abc} or {@code   DB_PASSWORD:  abc}: the key starts the line. */
    private static final Pattern LINE_KEY = Pattern.compile(
            "(?im)^([ \\t]*(?:-[ \\t]+)?[\"']?[\\w.-]*" + SENSITIVE + "[\"']?:[ \\t]+[\"']?)([^\\s\"']{4,})");

    private OutputRedactor() {
    }

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = PRIVATE_KEY.matcher(text).replaceAll(MASK);
        result = OPENSHIFT_TOKEN.matcher(result).replaceAll("sha256~" + MASK);
        result = BEARER.matcher(result).replaceAll("$1" + Matcher.quoteReplacement(MASK));
        result = JWT.matcher(result).replaceAll(MASK);
        result = URL_PASSWORD.matcher(result).replaceAll("$1" + Matcher.quoteReplacement(MASK) + "$3");
        result = YAML_ENV.matcher(result).replaceAll("$1" + Matcher.quoteReplacement(MASK));
        result = JSON_ENV.matcher(result).replaceAll("$1" + Matcher.quoteReplacement(MASK) + "$3");
        result = QUOTED_KEY.matcher(result).replaceAll("$1" + Matcher.quoteReplacement(MASK) + "$3");
        result = maskValue(ASSIGNMENT, result);
        result = maskValue(LINE_KEY, result);
        return result;
    }

    private static String maskValue(Pattern pattern, String text) {
        return pattern.matcher(text).replaceAll(match -> {
            String value = match.group(2);
            return Matcher.quoteReplacement(match.group(1) + (isReference(value) ? value : MASK));
        });
    }

    /** A pointer to where a value lives (or a value already masked) is not the value. */
    private static boolean isReference(String value) {
        return value.startsWith("[redacted") || value.startsWith("sha256~[") || value.startsWith("<")
                || value.startsWith("$(") || value.startsWith("${") || value.startsWith("/");
    }
}
