package com.triage.agent.bridge.domain;

/**
 * A model of one agent, as that agent reports it.
 *
 * @param maxInputTokens 0 when the agent does not say
 */
public record ModelInfo(String id, String name, String vendor, String family, String version,
        int maxInputTokens) {
}
