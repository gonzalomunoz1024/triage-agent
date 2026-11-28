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
 * @param history   whether it takes the conversation so far with a prompt ({@link AgentRun#history()}).
 *                  One that does not is sent the earlier messages as text, or continues its own
 *                  conversation ({@link AgentRun#session()})
 */
public record AgentInfo(String id, String label, boolean available, String problem, List<ModelInfo> models,
        Map<String, Object> details, boolean history) {

    public AgentInfo {
        models = models == null ? List.of() : List.copyOf(models);
        details = details == null ? Map.of() : Map.copyOf(details);
    }

    public AgentInfo(String id, String label, boolean available, String problem, List<ModelInfo> models,
            Map<String, Object> details) {
        this(id, label, available, problem, models, details, false);
    }

    public static AgentInfo unavailable(String id, String label, String problem) {
        return new AgentInfo(id, label, false, problem, List.of(), Map.of());
    }
}
