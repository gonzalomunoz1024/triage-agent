package com.triage.agent.bridge.ports.outbound;

import java.util.List;

import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.BridgeTool;

/** The connection to VS Code through the Triage Bridge extension, apart from the agents it brings. */
public interface BridgePort {

    BridgeStatus status();

    /** The tools the connected VS Code window can run for the app; empty when none is connected. */
    List<BridgeTool> tools();
}
