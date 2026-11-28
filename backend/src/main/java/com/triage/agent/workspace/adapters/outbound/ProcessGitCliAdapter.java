package com.triage.agent.workspace.adapters.outbound;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.ports.outbound.GitCliPort;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Runs the real {@code git} program with the person's own configuration and logins. The app holds
 * no credentials: git finds them where it always does (the keychain helper, the ssh agent).
 *
 * <p>git must never stop to ask something, because nobody would see the question. Terminal
 * prompts are switched off, and ssh runs in batch mode, so a missing login fails at once with a
 * message instead of waiting for a password.
 */
@Component
public class ProcessGitCliAdapter implements GitCliPort {

    static final Duration CONFIG_TIMEOUT = Duration.ofSeconds(10);

    private final String configuredPath;
    /** The ssh command git should use, with batch mode added; worked out once. */
    private volatile String sshCommand;

    public ProcessGitCliAdapter(@Value("${triage.workspace.git-path:}") String configuredPath) {
        this.configuredPath = configuredPath == null ? "" : configuredPath.trim();
    }

    @Override
    public Optional<String> binary() {
        if (!configuredPath.isEmpty()) {
            Path path = Path.of(configuredPath);
            return Files.isExecutable(path) ? Optional.of(path.toString()) : Optional.empty();
        }
        return ProcessRunner.find("git");
    }

    @Override
    public Mono<ProcessRunner.Output> run(Path directory, List<String> args, Duration timeout) {
        return Mono.fromCallable(() -> execute(directory, args, timeout)).subscribeOn(Schedulers.boundedElastic());
    }

    private ProcessRunner.Output execute(Path directory, List<String> args, Duration timeout)
            throws IOException, InterruptedException {
        String binary = binary().orElseThrow(() -> new IOException("git was not found on this machine"));
        List<String> command = new ArrayList<>();
        command.add(binary);
        // a remote helper that runs an arbitrary program is never needed here
        command.addAll(List.of("-c", "protocol.ext.allow=never"));
        command.addAll(args);
        return ProcessRunner.run(command, directory, environment(binary), timeout);
    }

    private Map<String, String> environment(String binary) {
        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("GIT_TERMINAL_PROMPT", "0");
        environment.put("GIT_PAGER", "cat");
        environment.put("PAGER", "cat");
        // do not take locks for a read such as git status, so the person's own git is never blocked
        environment.put("GIT_OPTIONAL_LOCKS", "0");
        environment.put("GIT_SSH_COMMAND", sshCommand(binary));
        return environment;
    }

    /**
     * Whatever ssh command the person already uses, plus batch mode. Their own choice (the
     * GIT_SSH_COMMAND variable, then core.sshCommand) is kept, because it may name a key.
     */
    private String sshCommand(String binary) {
        String known = sshCommand;
        if (known != null) {
            return known;
        }
        String base = System.getenv("GIT_SSH_COMMAND");
        if (base == null || base.isBlank()) {
            base = configured(binary, "core.sshCommand");
        }
        if (base == null || base.isBlank()) {
            base = "ssh";
        }
        String command = base.contains("BatchMode") ? base.strip() : base.strip() + " -o BatchMode=yes";
        sshCommand = command;
        return command;
    }

    private static String configured(String binary, String key) {
        try {
            ProcessRunner.Output output = ProcessRunner.run(List.of(binary, "config", "--get", key), null,
                    Map.of("GIT_TERMINAL_PROMPT", "0"), CONFIG_TIMEOUT);
            return output.succeeded() ? output.stdout().strip() : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
