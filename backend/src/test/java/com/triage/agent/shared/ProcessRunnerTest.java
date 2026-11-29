package com.triage.agent.shared;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessRunnerTest {

    private static final Duration WAIT = Duration.ofSeconds(20);

    @TempDir
    Path folder;

    private static List<String> sh(String script) {
        return List.of("/bin/sh", "-c", script);
    }

    @Test
    void keepsOutputAndErrorsApartUnlessAskedToMergeThem() throws Exception {
        ProcessRunner.Output apart = ProcessRunner.run(sh("echo out; echo err >&2; exit 4"), folder, Map.of(), WAIT);
        assertThat(apart.stdout()).isEqualTo("out\n");
        assertThat(apart.stderr()).isEqualTo("err\n");
        assertThat(apart.exitCode()).isEqualTo(4);
        assertThat(apart.succeeded()).isFalse();

        ProcessRunner.Output merged = ProcessRunner.run(new ProcessRunner.Start(
                sh("echo first; echo second >&2; echo third"), folder, null, null, true, 0, WAIT));
        // as a terminal shows it: in the order it was written
        assertThat(merged.stdout()).isEqualTo("first\nsecond\nthird\n");
        assertThat(merged.stderr()).isEmpty();
        assertThat(merged.succeeded()).isTrue();
    }

    @Test
    void aProcessDoesNotGetTheVariablesItMustNotSee() throws Exception {
        // a variable this test itself was started with, and that a shell does not set by itself
        Set<String> shellsOwn = Set.of("PATH", "PWD", "OLDPWD", "HOME", "IFS", "PS1", "PS2", "PS4", "SHLVL", "OPTIND",
                "PPID", "GIVEN");
        Optional<String> inherited = System.getenv().entrySet().stream()
                .filter(entry -> entry.getKey().matches("[A-Z][A-Z0-9_]*") && !shellsOwn.contains(entry.getKey())
                        && !entry.getValue().isEmpty())
                .map(Map.Entry::getKey).sorted().findFirst();
        Assumptions.assumeTrue(inherited.isPresent(), "this test needs one environment variable to take away");
        String name = inherited.get();
        String script = "echo \"inherited=${" + name + ":-gone}\"; echo \"given=${GIVEN:-gone}\"";

        ProcessRunner.Output all = ProcessRunner.run(sh(script), folder, Map.of("GIVEN", "yes"), WAIT);
        assertThat(all.stdout()).doesNotContain("inherited=gone").contains("given=yes");

        ProcessRunner.Output without = ProcessRunner.run(new ProcessRunner.Start(sh(script), folder,
                Map.of("GIVEN", "yes"), variable -> variable.equals(name) || variable.equals("GIVEN"), false, 0, WAIT));
        // what the app itself has is taken away; what the caller sets for this process is set
        assertThat(without.stdout()).contains("inherited=gone", "given=yes");
    }

    @Test
    void runsWhereItIsToldAndReadsNothing() throws Exception {
        ProcessRunner.Output output = ProcessRunner.run(sh("pwd; cat; echo done"), folder, Map.of(), WAIT);

        assertThat(output.stdout()).isEqualTo(folder.toRealPath() + "\ndone\n");
    }

    @Test
    void stopsAProcessThatPrintsMoreThanItMay() throws Exception {
        ProcessRunner.Output output = ProcessRunner.run(new ProcessRunner.Start(
                sh("while true; do echo 0123456789; done"), folder, null, null, true, 500, WAIT));

        assertThat(output.truncated()).isTrue();
        assertThat(output.timedOut()).isFalse();
        assertThat(output.stdout()).hasSize(500);
    }

    @Test
    void stopsAProcessThatRunsTooLongTogetherWithWhatItStarted() throws Exception {
        long started = System.nanoTime();

        ProcessRunner.Output output = ProcessRunner.run(new ProcessRunner.Start(sh("echo before; sleep 30 | cat; echo after"),
                folder, null, null, true, 0, Duration.ofMillis(400)));

        assertThat(output.timedOut()).isTrue();
        assertThat(output.exitCode()).isEqualTo(-1);
        assertThat(output.stdout()).isEqualTo("before\n");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10));
    }
}
