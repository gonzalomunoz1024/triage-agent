package com.triage.agent.bridge.domain;

/** A chat model the bridge can reach, as reported by VS Code's Language Model API. */
public record ModelInfo(String id, String name, String vendor, String family, String version,
        int maxInputTokens) {
}
