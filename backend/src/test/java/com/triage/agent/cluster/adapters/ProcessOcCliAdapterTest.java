package com.triage.agent.cluster.adapters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.cluster.adapters.outbound.ProcessOcCliAdapter;
import com.triage.agent.cluster.domain.OcResult;

/** Runs a small shell script in place of oc, so the real process handling is exercised. */
class ProcessOcCliAdapterTest {

    @TempDir
    Path dir;

    private ProcessOcCliAdapter adapterFor(String script) throws IOException {
        Path oc = dir.resolve("oc");
        Files.writeString(oc, "#!/bin/sh\n" + script + "\n");
        Files.setPosixFilePermissions(oc, PosixFilePermissions.fromString("rwx------"));
        return new ProcessOcCliAdapter(oc.toString());
    }

    @Test
    void passesEachArgumentThroughUntouched() throws IOException {
        ProcessOcCliAdapter adapter = adapterFor("for a in \"$@\"; do echo \"[$a]\"; done");

        OcResult result = adapter.run(List.of("get", "pods", "-l", "app in (a,b)", "$(whoami)", "a;b"),
                Duration.ofSeconds(10)).block();

        assertThat(result.succeeded()).isTrue();
        assertThat(result.stdout().lines()).containsExactly("[get]", "[pods]", "[-l]", "[app in (a,b)]", "[$(whoami)]",
                "[a;b]");
    }

    @Test
    void capturesBothStreamsAndTheExitCode() throws IOException {
        ProcessOcCliAdapter adapter = adapterFor("echo out; echo err >&2; exit 3");

        OcResult result = adapter.run(List.of("get"), Duration.ofSeconds(10)).block();

        assertThat(result.exitCode()).isEqualTo(3);
        assertThat(result.stdout().strip()).isEqualTo("out");
        assertThat(result.stderr().strip()).isEqualTo("err");
        assertThat(result.succeeded()).isFalse();
    }

    @Test
    void givesTheProcessNoInput() throws IOException {
        // a command that waits for a password must see end-of-file instead of hanging
        ProcessOcCliAdapter adapter = adapterFor("read answer; echo \"got:[$answer]\"");

        OcResult result = adapter.run(List.of("login"), Duration.ofSeconds(10)).block();

        assertThat(result.stdout().strip()).isEqualTo("got:[]");
    }

    @Test
    void stopsAProcessThatRunsTooLong() throws IOException {
        ProcessOcCliAdapter adapter = adapterFor("echo started; exec sleep 30");

        long started = System.nanoTime();
        OcResult result = adapter.run(List.of("get", "pods", "-w"), Duration.ofMillis(400)).block();

        assertThat(result.timedOut()).isTrue();
        assertThat(result.succeeded()).isFalse();
        assertThat(result.stdout()).contains("started");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(8));
    }

    @Test
    void stopsAProcessThatProducesTooMuch() throws IOException {
        ProcessOcCliAdapter adapter = adapterFor("exec yes aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");

        OcResult result = adapter.run(List.of("logs"), Duration.ofSeconds(20)).block();

        assertThat(result.truncated()).isTrue();
        assertThat(result.timedOut()).isFalse();
        assertThat(result.stdout().length()).isLessThanOrEqualTo(2_000_000);
    }

    @Test
    void reportsAMissingProgram() {
        ProcessOcCliAdapter adapter = new ProcessOcCliAdapter(dir.resolve("nope").toString());

        assertThat(adapter.binary()).isEmpty();
        assertThatThrownBy(() -> adapter.run(List.of("get"), Duration.ofSeconds(1)).block())
                .hasMessageContaining("oc was not found");
    }
}
