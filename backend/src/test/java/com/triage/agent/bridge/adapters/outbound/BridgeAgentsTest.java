package com.triage.agent.bridge.adapters.outbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.ModelInfo;

class BridgeAgentsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void withNothingConnectedEveryAgentIsListedWithWhatItNeeds() {
        List<AgentInfo> agents = BridgeAgents.offline();

        assertThat(agents).extracting(AgentInfo::id).containsExactly("copilot", "claude");
        assertThat(agents).allSatisfy(agent -> {
            assertThat(agent.available()).isFalse();
            assertThat(agent.problem()).isEqualTo(BridgeAgents.NOT_CONNECTED);
        });
    }

    @Test
    void anExtensionFromBeforeTheAgentListStillBringsCopilot() {
        ModelInfo gpt = new ModelInfo("gpt-4o", "GPT-4o", "copilot", "gpt-4o", "1", 64_000);

        List<AgentInfo> agents = BridgeAgents.beforeAgentList(List.of(gpt));

        assertThat(agents.get(0).available()).isTrue();
        assertThat(agents.get(0).models()).containsExactly(gpt);
        assertThat(agents.get(1).id()).isEqualTo("claude");
        assertThat(agents.get(1).available()).isFalse();
        assertThat(agents.get(1).problem()).contains("0.0.4");
    }

    @Test
    void anOldExtensionWithoutModelsSaysWhatCopilotNeeds() {
        AgentInfo copilot = BridgeAgents.beforeAgentList(List.of()).get(0);

        assertThat(copilot.available()).isFalse();
        assertThat(copilot.problem()).contains("Ping Copilot");
    }

    @Test
    void readsTheExtensionsOwnReportAsItIs() throws Exception {
        String report = """
                [
                  {"id": "copilot", "label": "Copilot", "available": true, "history": true,
                   "models": [{"id": "gpt-4o", "name": "GPT-4o", "vendor": "copilot", "family": "gpt-4o", "version": "1", "maxInputTokens": 64000}]},
                  {"id": "claude", "label": "Claude", "available": false, "problem": "Claude Code is not signed in.",
                   "models": [{"id": "opus", "name": "Claude Opus (latest)", "vendor": "anthropic", "family": "opus", "version": "", "maxInputTokens": 0}],
                   "details": {"version": "2.1.0", "source": "vscode-extension", "signedIn": false}},
                  {"id": "gemini", "label": "Gemini", "available": true, "problem": "ignored when available", "models": []},
                  {"label": "no id"}
                ]""";

        List<AgentInfo> agents = BridgeAgents.read(mapper.readTree(report), mapper);

        assertThat(agents).extracting(AgentInfo::id).containsExactly("copilot", "claude", "gemini");
        assertThat(agents.get(0).models().get(0).maxInputTokens()).isEqualTo(64_000);
        assertThat(agents.get(0).problem()).isNull();
        // only an agent that says so is sent a session's history
        assertThat(agents).extracting(AgentInfo::history).containsExactly(true, false, false);
        assertThat(agents.get(1).available()).isFalse();
        assertThat(agents.get(1).problem()).isEqualTo("Claude Code is not signed in.");
        assertThat(agents.get(1).details()).containsEntry("source", "vscode-extension").containsEntry("signedIn", false);
        // an agent this app has never heard of is passed on like the others
        assertThat(agents.get(2).available()).isTrue();
        assertThat(agents.get(2).problem()).isNull();
    }
}
