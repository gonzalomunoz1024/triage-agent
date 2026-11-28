package com.triage.agent.cluster.adapters.outbound;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.triage.agent.cluster.domain.OcResult;
import com.triage.agent.cluster.ports.outbound.OcCliPort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Runs the real {@code oc} program with {@link ProcessBuilder}. There is no shell in between, so
 * an argument is always one argument. The process inherits the app's environment, which is how it
 * finds the user's kubeconfig and proxy settings; the app itself never reads or stores a token.
 */
@Slf4j
@Component
public class ProcessOcCliAdapter implements OcCliPort {

    /** Hard ceiling on what is read from one process, to protect the app's memory. */
    static final int MAX_CAPTURED_CHARS = 2_000_000;

    private final String configuredPath;

    public ProcessOcCliAdapter(@Value("${triage.oc.path:}") String configuredPath) {
        this.configuredPath = configuredPath == null ? "" : configuredPath.trim();
    }

    @Override
    public Optional<String> binary() {
        if (!configuredPath.isEmpty()) {
            Path path = Path.of(configuredPath);
            return Files.isExecutable(path) ? Optional.of(path.toString()) : Optional.empty();
        }
        // an app started from Finder gets a short PATH, so the usual install locations are added
        Set<String> directories = new LinkedHashSet<>();
        String path = System.getenv("PATH");
        if (path != null) {
            directories.addAll(List.of(path.split(java.io.File.pathSeparator)));
        }
        String home = System.getProperty("user.home", "");
        directories.addAll(List.of("/usr/local/bin", "/opt/homebrew/bin", home + "/bin", home + "/.local/bin"));
        for (String directory : directories) {
            if (directory.isBlank()) {
                continue;
            }
            Path candidate = Path.of(directory, "oc");
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return Optional.of(candidate.toString());
            }
        }
        return Optional.empty();
    }

    @Override
    public Mono<OcResult> run(List<String> args, Duration timeout) {
        return Mono.fromCallable(() -> execute(args, timeout)).subscribeOn(Schedulers.boundedElastic());
    }

    private OcResult execute(List<String> args, Duration timeout) throws IOException, InterruptedException {
        String binary = binary().orElseThrow(() -> new IOException("oc was not found on this machine"));
        List<String> command = new ArrayList<>();
        command.add(binary);
        command.addAll(args);

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        Process process = builder.start();
        Capture stdout = new Capture(process.getInputStream(), process);
        Capture stderr = new Capture(process.getErrorStream(), process);
        CompletableFuture<Void> readers = CompletableFuture.allOf(
                CompletableFuture.runAsync(stdout), CompletableFuture.runAsync(stderr));

        boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
        try {
            readers.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("oc output readers did not finish cleanly", e);
        }
        boolean truncated = stdout.truncated || stderr.truncated;
        // a process stopped for producing too much is reported as truncated, not as timed out
        boolean timedOut = !finished && !truncated;
        int exitCode = finished && !truncated ? process.exitValue() : (truncated ? 0 : -1);
        return new OcResult(exitCode, stdout.text(), stderr.text(), timedOut, truncated);
    }

    /** Drains one stream; stops the process once the ceiling is reached. */
    private static final class Capture implements Runnable {
        private final InputStream stream;
        private final Process process;
        private final StringBuilder text = new StringBuilder();
        volatile boolean truncated;

        Capture(InputStream stream, Process process) {
            this.stream = stream;
            this.process = process;
        }

        @Override
        public void run() {
            char[] buffer = new char[8192];
            try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                int read;
                while ((read = reader.read(buffer)) != -1) {
                    synchronized (text) {
                        int room = MAX_CAPTURED_CHARS - text.length();
                        text.append(buffer, 0, Math.min(read, Math.max(room, 0)));
                        if (read >= room) {
                            truncated = true;
                        }
                    }
                    if (truncated) {
                        process.destroyForcibly();
                        return;
                    }
                }
            } catch (IOException e) {
                // the stream closes when the process is stopped; what was read so far is kept
            }
        }

        String text() {
            synchronized (text) {
                return text.toString();
            }
        }
    }
}
