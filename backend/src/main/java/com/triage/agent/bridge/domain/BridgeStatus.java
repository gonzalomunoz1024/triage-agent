package com.triage.agent.bridge.domain;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * What the UI shows about the VS Code side and the agents a prompt can go to.
 *
 * @param windows     VS Code windows currently connected (each runs its own copy of the extension)
 * @param testMode    true when the fake bridge is connected instead of VS Code
 * @param environment versions and feature flags reported by the extension, for diagnosis
 * @param agents      every agent and where it stands; listed even when VS Code is not connected
 */
public record BridgeStatus(boolean connected, int windows, Instant connectedSince, boolean testMode,
        Map<String, Object> environment, List<AgentInfo> agents, String pairingTokenFile) {

    public static BridgeStatus offline(String pairingTokenFile) {
        return new BridgeStatus(false, 0, null, false, Map.of(), List.of(), pairingTokenFile);
    }

    public BridgeStatus withAgents(List<AgentInfo> agents) {
        return new BridgeStatus(connected, windows, connectedSince, testMode, environment, List.copyOf(agents),
                pairingTokenFile);
    }
}
