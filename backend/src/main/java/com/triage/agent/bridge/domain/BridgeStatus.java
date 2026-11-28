package com.triage.agent.bridge.domain;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * What the UI shows about the VS Code side.
 *
 * @param windows     VS Code windows currently connected (each runs its own copy of the extension)
 * @param testMode    true when the fake bridge is connected instead of VS Code
 * @param environment versions and feature flags reported by the extension, for diagnosis
 */
public record BridgeStatus(boolean connected, int windows, Instant connectedSince, boolean testMode,
        Map<String, Object> environment, List<ModelInfo> models, String pairingTokenFile) {

    public static BridgeStatus offline(String pairingTokenFile) {
        return new BridgeStatus(false, 0, null, false, Map.of(), List.of(), pairingTokenFile);
    }
}
