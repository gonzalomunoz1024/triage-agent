package com.triage.agent.watch.adapters;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.triage.agent.watch.adapters.outbound.FileWatchStoreAdapter;
import com.triage.agent.watch.domain.Signal;
import com.triage.agent.watch.domain.Watch;
import com.triage.agent.watch.ports.outbound.WatchStorePort;

class FileWatchStoreAdapterTest {

    private static final Instant NOW = Instant.parse("2026-11-28T10:00:00Z");

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @TempDir
    Path home;

    @Test
    void whatIsSavedIsReadBack() throws Exception {
        FileWatchStoreAdapter store = new FileWatchStoreAdapter(home.resolve("triage").toString(), mapper);
        Watch watch = Watch.create("w_1", "east", "api.east.example", "payments", "app=checkout", List.of("timeout"), NOW);
        Signal signal = new Signal("s_1", "w_1", Signal.CRASH_LOOP, Signal.CRITICAL, "checkout is crash looping",
                "checkout", "checkout-7d9f8b6c5-x2x7q", "app", NOW, NOW.plusSeconds(30), 3, List.of("a line"),
                Signal.TRIAGED, "run_42");

        assertThat(store.load()).isEqualTo(WatchStorePort.Kept.NOTHING);
        store.save(new WatchStorePort.Kept(List.of(watch), List.of(signal)));

        WatchStorePort.Kept kept = new FileWatchStoreAdapter(home.resolve("triage").toString(), mapper).load();
        assertThat(kept.watches()).containsExactly(watch);
        assertThat(kept.signals()).containsExactly(signal);

        Path file = home.resolve("triage").resolve("watches.json");
        assertThat(Files.getPosixFilePermissions(file))
                .containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        assertThat(home.resolve("triage").resolve("watches.json.part")).doesNotExist();
    }

    @Test
    void aFileThatCannotBeReadIsNothing() throws Exception {
        Files.writeString(home.resolve("watches.json"), "{ not json");

        assertThat(new FileWatchStoreAdapter(home.toString(), mapper).load()).isEqualTo(WatchStorePort.Kept.NOTHING);

        Files.writeString(home.resolve("watches.json"), "{\"watches\": null}");
        assertThat(new FileWatchStoreAdapter(home.toString(), mapper).load().watches()).isEmpty();
    }
}
