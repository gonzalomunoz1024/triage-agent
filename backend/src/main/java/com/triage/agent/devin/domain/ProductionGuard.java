package com.triage.agent.devin.domain;

import java.util.regex.Pattern;

/**
 * Decides whether a triage touches production. When it does, the evidence always stops for the
 * user's review before it leaves this Mac, and every follow-up command asks first: production logs
 * are the most likely to hold customer data, and the user knows that data best.
 */
public final class ProductionGuard {

    private ProductionGuard() {
    }

    /**
     * @param pattern what counts as production; null switches the guard off
     * @return a sentence for the user saying why the guard applies, or null when it does not
     */
    public static String reason(Pattern pattern, ClusterTarget cluster) {
        if (pattern == null || cluster == null || !cluster.present()) {
            return null;
        }
        String what = matches(pattern, cluster.namespace()) ? "The namespace " + cluster.namespace()
                : matches(pattern, cluster.context()) ? "The cluster login " + cluster.context()
                        : matches(pattern, cluster.environment()) ? "The environment " + cluster.environment() : null;
        return what == null ? null : what + " looks like production, so the evidence always stops for your review "
                + "before it leaves this Mac, and follow-up commands always ask first.";
    }

    private static boolean matches(Pattern pattern, String value) {
        return value != null && pattern.matcher(value).find();
    }
}
