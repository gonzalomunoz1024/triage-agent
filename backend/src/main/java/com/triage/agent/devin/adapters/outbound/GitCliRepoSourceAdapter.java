package com.triage.agent.devin.adapters.outbound;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import com.triage.agent.shared.OutputRedactor;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.devin.ports.outbound.RepoSourcePort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Fetches a repository with the {@code git} on this Mac, using whatever credentials git already
 * has (Keychain credential helper, SSH agent, gh auth). The app never asks for or stores a GitHub
 * token. A shallow clone of one branch keeps it quick. Git never prompts: if credentials are
 * missing the clone fails with git's own message.
 */
@Slf4j
@Component
public class GitCliRepoSourceAdapter implements RepoSourcePort {

    private final DevinProperties properties;

    public GitCliRepoSourceAdapter(DevinProperties properties) {
        this.properties = properties;
    }

    @Override
    public Mono<Path> checkout(RepoTarget repo, Path workDir) {
        return Mono.fromCallable(() -> {
            if (repo.localPath() != null) {
                Path local = Path.of(repo.localPath().replaceFirst("^~", System.getProperty("user.home")));
                if (!Files.isDirectory(local)) {
                    throw new IllegalStateException("The folder " + repo.localPath() + " does not exist.");
                }
                return local;
            }
            Path target = workDir.resolve(repo.shortName().replaceAll("[^A-Za-z0-9._-]", "_"));
            List<String> command = new ArrayList<>(List.of("git", "clone", "--depth", "1", "--single-branch",
                    "--no-tags"));
            if (repo.branch() != null) {
                command.addAll(List.of("--branch", repo.branch()));
            }
            command.addAll(List.of(cloneUrl(repo), target.toString()));
            run(command, repo.repo(), workDir.resolve("git-clone-" + repo.shortName().replaceAll("[^A-Za-z0-9._-]", "_") + ".log"));
            return target;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    String cloneUrl(RepoTarget repo) {
        return properties.git().baseUrl() + "/" + repo.repo() + ".git";
    }

    private void run(List<String> command, String label, Path logFile) throws IOException, InterruptedException {
        // output goes to a file so a chatty git can never fill a pipe and stall
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(logFile.toFile());
        Map<String, String> env = builder.environment();
        env.put("GIT_TERMINAL_PROMPT", "0");
        env.put("GCM_INTERACTIVE", "never");
        env.put("GIT_LFS_SKIP_SMUDGE", "1");
        Process process = builder.start();
        process.getOutputStream().close();
        boolean finished = process.waitFor(properties.git().timeout().toSeconds(), TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            throw new IllegalStateException("git clone of " + label + " took longer than "
                    + properties.git().timeout().toSeconds() + " seconds.");
        }
        byte[] output = Files.isRegularFile(logFile) ? Files.readAllBytes(logFile) : new byte[0];
        if (process.exitValue() != 0) {
            String message = OutputRedactor.redact(new String(output, StandardCharsets.UTF_8)).strip();
            log.info("git clone of {} failed: {}", label, message);
            throw new IllegalStateException("git could not fetch " + label + " from " + properties.git().baseUrl()
                    + ": " + lastLines(message) + " Check that git on this Mac can clone it (in Terminal: git clone "
                    + properties.git().baseUrl() + "/" + label + ".git).");
        }
    }

    private static String lastLines(String text) {
        List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
        return String.join(" ", lines.subList(Math.max(0, lines.size() - 2), lines.size()));
    }
}
