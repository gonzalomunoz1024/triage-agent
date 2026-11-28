package com.triage.agent.devin.adapters;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.triage.agent.devin.adapters.outbound.FileTriageStoreAdapter;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.TimelineEntry;

class FileTriageStoreAdapterTest {

    @TempDir
    Path home;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    void savesAndLoadsTriagesAndGeneratedPlaybookIds() throws Exception {
        FileTriageStoreAdapter store = new FileTriageStoreAdapter(home.toString(), mapper);
        DevinTriage triage = DevinTriage.start("dt-1", Instant.parse("2026-11-28T10:00:00Z"),
                new DevinTriageRequest(null, "broken", List.of(), List.of(), null, null, null, false))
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
}
