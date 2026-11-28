package com.triage.agent.bridge.domain;

import java.util.List;

/**
 * @param sessions newest first
 * @param folder   where sessions are kept on this machine; null when they are not kept
 */
public record SessionList(List<SessionSummary> sessions, String folder) {
}
