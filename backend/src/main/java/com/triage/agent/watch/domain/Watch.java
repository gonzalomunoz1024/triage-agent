package com.triage.agent.watch.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * A namespace the app keeps an eye on: the state of its pods, its warning events and what its pods
 * log. Everything is read with the person's own {@code oc} login, and nothing is ever changed.
 *
 * @param context   the kubeconfig context the commands run with, which is what {@code --context} takes
 * @param cluster   what the person calls the cluster, for the screen
 * @param selector  a label selector that narrows the watch to some workloads; null for the whole namespace
 * @param patterns  the person's own regular expressions: a log line that matches one is a signal
 * @param paused    kept, but not looked at
 */
public record Watch(String id, String context, String cluster, String namespace, String selector,
        List<String> patterns, boolean paused, Instant createdAt) {

    public static final int MAX_PATTERNS = 8;
    public static final int MAX_PATTERN_CHARS = 200;
    static final int MAX_NAME_CHARS = 253;

    /** The same shape {@code oc} accepts for a name; it never starts with a dash, so it is never read as a flag. */
    private static final Pattern CONTEXT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@+=~-]*");
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");
    private static final Pattern SELECTOR = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/=!,() -]*");

    public Watch {
        patterns = patterns == null ? List.of() : List.copyOf(patterns);
    }

    /**
     * A new watch from what the person typed.
     *
     * @throws IllegalArgumentException with a sentence for the person when something cannot be watched
     */
    public static Watch create(String id, String context, String cluster, String namespace, String selector,
            List<String> patterns, Instant now) {
        String cleanContext = trimmed(context);
        if (cleanContext.isEmpty()) {
            throw new IllegalArgumentException("Choose the cluster to watch.");
        }
        if (cleanContext.length() > MAX_NAME_CHARS || !CONTEXT.matcher(cleanContext).matches()) {
            throw new IllegalArgumentException("\"" + cleanContext + "\" is not the name of a cluster login.");
        }
        String cleanNamespace = trimmed(namespace);
        if (cleanNamespace.isEmpty()) {
            throw new IllegalArgumentException("Name the namespace to watch.");
        }
        if (!NAMESPACE.matcher(cleanNamespace).matches()) {
            throw new IllegalArgumentException("\"" + cleanNamespace + "\" is not a namespace name: lower-case "
                    + "letters, digits and dashes only.");
        }
        String cleanSelector = trimmed(selector);
        if (!cleanSelector.isEmpty() && (cleanSelector.length() > MAX_PATTERN_CHARS
                || !SELECTOR.matcher(cleanSelector).matches())) {
            throw new IllegalArgumentException("\"" + cleanSelector + "\" is not a label selector. "
                    + "Write it as you would after \"oc get pods -l\", for example app=checkout.");
        }
        List<String> kept = new ArrayList<>();
        for (String pattern : patterns == null ? List.<String>of() : patterns) {
            String clean = trimmed(pattern);
            if (clean.isEmpty() || kept.contains(clean)) {
                continue;
            }
            if (clean.length() > MAX_PATTERN_CHARS) {
                throw new IllegalArgumentException("A pattern is longer than " + MAX_PATTERN_CHARS + " characters.");
            }
            try {
                Pattern.compile(clean);
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException("\"" + clean + "\" is not a regular expression: " + e.getDescription()
                        + ".");
            }
            kept.add(clean);
        }
        if (kept.size() > MAX_PATTERNS) {
            throw new IllegalArgumentException("A watch takes at most " + MAX_PATTERNS + " patterns of your own.");
        }
        String shown = trimmed(cluster);
        return new Watch(id, cleanContext, shown.isEmpty() ? cleanContext : limit(shown, MAX_NAME_CHARS), cleanNamespace,
                cleanSelector.isEmpty() ? null : cleanSelector, kept, false, now);
    }

    public Watch withPaused(boolean value) {
        return new Watch(id, context, cluster, namespace, selector, patterns, value, createdAt);
    }

    /** What the watch looks at, in a few words: {@code payments on east.example.com}. */
    public String where() {
        return namespace + (selector == null ? "" : " (" + selector + ")") + " on " + cluster;
    }

    private static String trimmed(String value) {
        return value == null ? "" : value.strip();
    }

    private static String limit(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
