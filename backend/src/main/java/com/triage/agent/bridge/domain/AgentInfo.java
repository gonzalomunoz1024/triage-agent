package com.triage.agent.bridge.domain;

import java.util.List;
import java.util.Map;

/**
 * One AI agent a prompt can be sent to, and where it stands right now.
 *
 * @param id        stable id sent with a prompt, for example {@code copilot} or {@code claude}
 * @param available whether a prompt can be sent to it now
 * @param problem   when it is not available, one sentence the person can act on; otherwise null
 * @param models    the models the person can pick from; with none picked the agent decides
 * @param details   versions and paths reported by the agent's host, for diagnosis; no secrets
 */
public record AgentInfo(String id, String label, boolean available, String problem, List<ModelInfo> models,
        Map<String, Object> details) {

    public AgentInfo {
        models = models == null ? List.of() : List.copyOf(models);
        details = details == null ? Map.of() : Map.copyOf(details);
    }

    public static AgentInfo unavailable(String id, String label, String problem) {
        return new AgentInfo(id, label, false, problem, List.of(), Map.of());
    }
}
