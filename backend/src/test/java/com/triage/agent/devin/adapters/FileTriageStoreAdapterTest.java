package com.triage.agent.devin.adapters;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.devin.adapters.outbound.FileTriageStoreAdapter;
import com.triage.agent.devin.domain.ClusterTarget;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.EvidenceRequest;
import com.triage.agent.devin.domain.TimelineEntry;

class FileTriageStoreAdapterTest {

    @TempDir
    Path home;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    void savesAndLoadsTriagesAndGeneratedPlaybookIds() throws Exception {
        FileTriageStoreAdapter store = new FileTriageStoreAdapter(home.toString(), mapper);
        DevinTriage triage = DevinTriage.start("dt-1", Instant.parse("2026-11-28T10:00:00Z"),
                DevinTriageRequest.of(null, "broken", List.of(), List.of(), null, null, null, false))
                .log(Instant.parse("2026-11-28T10:00:01Z"), TimelineEntry.STEP, "Started");

        store.save(triage);
        store.rememberPlaybook("abc", "playbook-1");

        FileTriageStoreAdapter reopened = new FileTriageStoreAdapter(home.toString(), mapper);
        assertThat(reopened.loadAll()).containsExactly(triage);
        assertThat(reopened.playbookIds()).containsEntry("abc", "playbook-1");
        assertThat(Files.exists(home.resolve("devin/triages/dt-1/triage.json"))).isTrue();

        reopened.forgetPlaybook("abc");
        assertThat(reopened.playbookIds()).isEmpty();
    }

    @Test
    void loadsATriageSavedBeforeARequestCouldHoldAnyCommand() throws Exception {
        FileTriageStoreAdapter store = new FileTriageStoreAdapter(home.toString(), mapper);
        EvidenceRequest request = new EvidenceRequest("r1", EvidenceRequest.DEVIN, "e1",
                Instant.parse("2026-11-20T10:04:00Z"), List.of(
                        new EvidenceRequest.Command("oc get pods", List.of("get", "pods", "-n", "checkout"), true, null,
                                true, null, null),
                        new EvidenceRequest.Command("oc get pods -n payments", List.of("get", "pods", "-n", "payments"),
                                true, null, false, null, null),
                        new EvidenceRequest.Command("oc delete pod x", List.of("delete", "pod", "x"), false,
                                "not allowed", true, null, null)),
                EvidenceRequest.Status.PENDING, null);
        store.save(DevinTriage.start("dt-old", Instant.parse("2026-11-20T10:00:00Z"),
                DevinTriageRequest.of(null, "broken", List.of(), List.of(), ClusterTarget.of(null, "checkout", null, null),
                        null, null, false)).withAutoCollect(true).addRequest(request));

        // as the file was written then: no switch for other commands, and a command had no kind and no level
        Path file = home.resolve("devin/triages/dt-old/triage.json");
        ObjectNode saved = (ObjectNode) mapper.readTree(file.toFile());
        assertThat(saved.has("autoRun")).isTrue();
        saved.remove("autoRun");
        for (JsonNode command : saved.get("requests").get(0).get("commands")) {
            assertThat(command.get("kind").asText()).isEqualTo("oc");
            ((ObjectNode) command).remove(List.of("kind", "risk", "riskReason"));
        }
        mapper.writeValue(file.toFile(), saved);

        DevinTriage loaded = new FileTriageStoreAdapter(home.toString(), mapper).loadAll().get(0);

        assertThat(loaded.autoRun()).isFalse();
        assertThat(loaded.autoCollect()).isTrue();
        List<EvidenceRequest.Command> commands = loaded.requests().get(0).commands();
        assertThat(commands).extracting(EvidenceRequest.Command::kind).containsOnly(EvidenceRequest.Command.OC);
        // inside the triage it could run by itself, outside it asked: that is what the levels say now
        assertThat(commands).extracting(EvidenceRequest.Command::risk)
                .containsExactly(ToolRisk.ASK, ToolRisk.ALWAYS_ASK, null);
        assertThat(commands).extracting(EvidenceRequest.Command::allowed).containsExactly(true, true, false);
        assertThat(loaded.runsWithoutAsking(loaded.requests().get(0))).isFalse();
        EvidenceRequest inside = loaded.requests().get(0).withCommands(List.of(commands.get(0), commands.get(2)));
        assertThat(loaded.runsWithoutAsking(inside)).isTrue();
        assertThat(loaded.withAutoCollect(false).runsWithoutAsking(inside)).isFalse();
        assertThat(loaded.withGuard("looks like production").runsWithoutAsking(inside)).isFalse();
    }

    @Test
    void aCommandThatWasRefusedIsNotSavedWithALevel() throws Exception {
        EvidenceRequest.Command refused = EvidenceRequest.Command.blocked("shell", "ls", List.of(), "switched off");
        EvidenceRequest.Command runnable = EvidenceRequest.Command.runnable("shell", "ls", List.of(),
                ToolRisk.alwaysAsk("It deletes files"), false);

        assertThat(mapper.writeValueAsString(refused)).contains("\"kind\":\"shell\"").doesNotContain("risk");
        assertThat(mapper.writeValueAsString(runnable)).contains("\"risk\":\"always_ask\"",
                "\"riskReason\":\"It deletes files\"");
        assertThat(mapper.readValue(mapper.writeValueAsString(runnable), EvidenceRequest.Command.class))
                .isEqualTo(runnable);
        // a level that asks for nothing is not one a command can have: it asks at least
        assertThat(EvidenceRequest.Command.runnable("shell", "ls", List.of(), ToolRisk.none(), false).risk())
                .isEqualTo(ToolRisk.ASK);
    }
}
