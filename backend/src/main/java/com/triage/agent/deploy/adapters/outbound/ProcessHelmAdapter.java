package com.triage.agent.deploy.adapters.outbound;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.triage.agent.deploy.ports.outbound.HelmPort;
import com.triage.agent.shared.ProcessRunner;

import lombok.extern.slf4j.Slf4j;

/**
 * Runs {@code helm template} from the person's own install. Rendering is local: helm does not talk
 * to a cluster in template mode, and it is never asked to fetch chart dependencies.
 */
@Slf4j
@Component
public class ProcessHelmAdapter implements HelmPort {

    static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final String configuredPath;

    public ProcessHelmAdapter(@Value("${triage.deploy.helm-path:}") String configuredPath) {
        this.configuredPath = configuredPath == null ? "" : configuredPath.strip();
    }

    @Override
    public Optional<String> template(Path chart, Path valuesFile, String releaseName) {
        Optional<String> binary = configuredPath.isEmpty() ? ProcessRunner.find("helm")
                : Optional.of(configuredPath).filter(path -> Files.isExecutable(Path.of(path)));
        if (binary.isEmpty() || !releaseName.matches("[a-z0-9]([a-z0-9-]{0,51}[a-z0-9])?")) {
            return Optional.empty();
        }
        List<String> command = new ArrayList<>(List.of(binary.get(), "template", releaseName, chart.toString()));
        if (Files.isRegularFile(valuesFile)) {
            command.addAll(List.of("-f", valuesFile.toString()));
        }
        try {
            ProcessRunner.Output output = ProcessRunner.run(command, chart, Map.of(), TIMEOUT);
            if (!output.succeeded() || output.truncated()) {
                log.info("helm template of {} did not render: {}", chart, output.stderr().strip());
                return Optional.empty();
            }
            return Optional.of(output.stdout());
        } catch (IOException e) {
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }
}
