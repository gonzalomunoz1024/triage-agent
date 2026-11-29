package com.triage.agent.shared;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import lombok.extern.slf4j.Slf4j;

/**
 * Runs a command-line program with {@link ProcessBuilder} and waits for it to end. There is no
 * shell in between, so an argument is always one argument. The process inherits the app's
 * environment, which is how it finds the person's own logins and proxy settings.
 */
@Slf4j
public final class ProcessRunner {

    /** Hard ceiling on what is read from one process, to protect the app's memory. */
    public static final int MAX_CAPTURED_CHARS = 2_000_000;

    /**
     * What one process produced.
     *
     * @param exitCode  the process exit code, or -1 when it did not finish
     * @param timedOut  the process was stopped because it ran too long
     * @param truncated more output was produced than was kept
     */
    public record Output(int exitCode, String stdout, String stderr, boolean timedOut, boolean truncated) {

        public boolean succeeded() {
            return exitCode == 0 && !timedOut;
        }
    }

    private ProcessRunner() {
    }

    /**
     * Finds a program by name: on the PATH, then in the usual install folders, because an app
     * started from Finder gets a short PATH.
     */
    public static Optional<String> find(String program) {
        Set<String> directories = new LinkedHashSet<>();
        String path = System.getenv("PATH");
        if (path != null) {
            directories.addAll(List.of(path.split(java.io.File.pathSeparator)));
        }
        String home = System.getProperty("user.home", "");
        directories.addAll(List.of("/usr/local/bin", "/opt/homebrew/bin", "/usr/bin", home + "/bin", home + "/.local/bin"));
        for (String directory : directories) {
            if (directory.isBlank()) {
                continue;
            }
            Path candidate = Path.of(directory, program);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return Optional.of(candidate.toString());
            }
        }
        return Optional.empty();
    }

    /**
     * How one process is started, for a caller that needs more say than
     * {@link #run(List, Path, Map, Duration)} gives.
     *
     * @param directory   where to run, or null for the app's own folder
     * @param environment variables to set on top of the app's own
     * @param without     which of the app's own variables the process must not get, by name; null for
     *                    none. It keeps a command that is run for somebody else away from the app's
     *                    own credentials
     * @param mergeErrors what the process writes as errors goes into {@link Output#stdout()}, in the
     *                    order both were written, as a terminal shows it
     * @param maxChars    stop the process once it has printed this much; at most
     *                    {@link #MAX_CAPTURED_CHARS}, which is also what 0 means
     */
    public record Start(List<String> command, Path directory, Map<String, String> environment,
            Predicate<String> without, boolean mergeErrors, int maxChars, Duration timeout) {

        public Start {
            command = List.copyOf(command);
            environment = environment == null ? Map.of() : Map.copyOf(environment);
            maxChars = maxChars <= 0 ? MAX_CAPTURED_CHARS : Math.min(maxChars, MAX_CAPTURED_CHARS);
        }
    }

    /**
     * @param directory   where to run, or null for the app's own folder
     * @param environment variables to set on top of the app's own
     * @throws IOException when the program cannot be started at all
     */
    public static Output run(List<String> command, Path directory, Map<String, String> environment, Duration timeout)
            throws IOException, InterruptedException {
        return run(new Start(command, directory, environment, null, false, 0, timeout));
    }

    /** @throws IOException when the program cannot be started at all */
    public static Output run(Start start) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(start.command());
        if (start.directory() != null) {
            builder.directory(start.directory().toFile());
        }
        if (start.without() != null) {
            builder.environment().keySet().removeIf(start.without());
        }
        builder.environment().putAll(start.environment());
        builder.redirectErrorStream(start.mergeErrors());
        // nothing can be typed into it: a program that asks a question sees end-of-file
        builder.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        Process process = builder.start();
        Capture stdout = new Capture(process.getInputStream(), process, start.maxChars());
        Capture stderr = new Capture(process.getErrorStream(), process, start.maxChars());
        CompletableFuture<Void> readers = CompletableFuture.allOf(
                CompletableFuture.runAsync(stdout), CompletableFuture.runAsync(stderr));

        boolean finished;
        try {
            finished = process.waitFor(start.timeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // the caller gave up (a cancelled request): do not leave the program running
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            throw e;
        }
        if (!finished) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            process.waitFor(2, TimeUnit.SECONDS);
        }
        try {
            readers.get(2, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.debug("output readers did not finish cleanly", e);
        }
        boolean truncated = stdout.truncated || stderr.truncated;
        // a process stopped for producing too much is reported as truncated, not as timed out
        boolean timedOut = !finished && !truncated;
        int exitCode = finished && !truncated ? process.exitValue() : (truncated ? 0 : -1);
        return new Output(exitCode, stdout.text(), stderr.text(), timedOut, truncated);
    }

    /** Drains one stream; stops the process once the ceiling is reached. */
    private static final class Capture implements Runnable {
        private final InputStream stream;
        private final Process process;
        private final int ceiling;
        private final StringBuilder text = new StringBuilder();
        volatile boolean truncated;

        Capture(InputStream stream, Process process, int ceiling) {
            this.stream = stream;
            this.process = process;
            this.ceiling = ceiling;
        }

        @Override
        public void run() {
            char[] buffer = new char[8192];
            try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
                int read;
                while ((read = reader.read(buffer)) != -1) {
                    synchronized (text) {
                        int room = ceiling - text.length();
                        text.append(buffer, 0, Math.min(read, Math.max(room, 0)));
                        if (read >= room) {
                            truncated = true;
                        }
                    }
                    if (truncated) {
                        // a shell is stopped together with what it started
                        process.descendants().forEach(ProcessHandle::destroyForcibly);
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
