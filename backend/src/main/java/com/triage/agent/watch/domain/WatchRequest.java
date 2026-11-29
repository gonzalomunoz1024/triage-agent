package com.triage.agent.watch.domain;

import java.util.List;

/**
 * What the person fills in to start a watch.
 *
 * @param context   the cluster login to look with
 * @param cluster   what the page calls that cluster; the context name when left out
 * @param selector  optional label selector
 * @param patterns  optional regular expressions of their own
 */
public record WatchRequest(String context, String cluster, String namespace, String selector, List<String> patterns) {
}
