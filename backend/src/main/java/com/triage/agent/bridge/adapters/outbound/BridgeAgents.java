package com.triage.agent.bridge.adapters.outbound;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.ModelInfo;

/**
 * The agents behind the Triage Bridge extension, as the app lists them.
 *
 * <p>A current extension reports its agents itself, and that report is passed on as it is. This
 * class covers the two moments when there is no report: nothing is connected, or the connected
 * extension is from before the agent list (up to 0.0.3) and only ever listed Copilot's models.
 * It is the only place on this side that names an agent.
 */
final class BridgeAgents {

    static final String COPILOT = "copilot";
    static final String CLAUDE = "claude";

    static final String NOT_CONNECTED = "Triage Bridge is not connected. Open VS Code with the extension installed.";
    static final String NO_COPILOT_MODELS = "VS Code is connected but reports no Copilot models. In VS Code, run "
            + "\"Triage Bridge: Ping Copilot\" and allow access when asked.";
    static final String CLAUDE_NEEDS_UPDATE = "This Triage Bridge is from before Claude was added. Install Triage "
            + "Bridge 0.0.4 or later in VS Code.";

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    /** Id and label of each agent the extension is known to bring, in the order the page shows them. */
    private static final List<AgentInfo> KNOWN = List.of(
            AgentInfo.unavailable(COPILOT, "Copilot", null),
            AgentInfo.unavailable(CLAUDE, "Claude", null));

    private BridgeAgents() {
    }

    /** With nothing connected the agents are still listed, so the page can say what each one needs. */
    static List<AgentInfo> offline() {
        return KNOWN.stream().map(agent -> AgentInfo.unavailable(agent.id(), agent.label(), NOT_CONNECTED)).toList();
    }

    /** An extension from before the agent list: Copilot is what its model list says, Claude needs an update. */
    static List<AgentInfo> beforeAgentList(List<ModelInfo> copilotModels) {
        return KNOWN.stream().map(agent -> {
            if (!agent.id().equals(COPILOT)) {
                return AgentInfo.unavailable(agent.id(), agent.label(), CLAUDE_NEEDS_UPDATE);
            }
            return copilotModels.isEmpty()
                    ? AgentInfo.unavailable(agent.id(), agent.label(), NO_COPILOT_MODELS)
                    : new AgentInfo(agent.id(), agent.label(), true, null, copilotModels, Map.of());
        }).toList();
    }

    /** The extension's own report, see {@code AgentInfo} in triage-bridge/src/protocol.ts. */
    static List<AgentInfo> read(JsonNode array, ObjectMapper mapper) {
        List<AgentInfo> agents = new ArrayList<>();
        for (JsonNode agent : array) {
            String id = agent.path("id").asText("");
            if (id.isEmpty()) {
                continue;
            }
            boolean available = agent.path("available").asBoolean(false);
            String problem = agent.path("problem").asText("");
            agents.add(new AgentInfo(id, agent.path("label").asText(id), available,
                    available || problem.isEmpty() ? null : problem,
                    readModels(agent.path("models")),
                    agent.path("details").isObject() ? mapper.convertValue(agent.path("details"), MAP) : Map.of(),
                    agent.path("history").asBoolean(false)));
        }
        return List.copyOf(agents);
    }

    static List<ModelInfo> readModels(JsonNode array) {
        List<ModelInfo> models = new ArrayList<>();
        for (JsonNode model : array) {
            models.add(new ModelInfo(model.path("id").asText(), model.path("name").asText(),
                    model.path("vendor").asText(), model.path("family").asText(),
                    model.path("version").asText(), model.path("maxInputTokens").asInt()));
        }
        return List.copyOf(models);
    }
}
