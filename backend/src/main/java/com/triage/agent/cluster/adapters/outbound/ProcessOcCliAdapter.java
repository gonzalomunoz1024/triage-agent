package com.triage.agent.cluster.adapters.outbound;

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

import com.triage.agent.cluster.domain.OcResult;
import com.triage.agent.cluster.ports.outbound.OcCliPort;
import com.triage.agent.shared.ProcessRunner;

import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Runs the real {@code oc} program. There is no shell in between, so an argument is always one
 * argument. The process inherits the app's environment, which is how it finds the user's
 * kubeconfig and proxy settings; the app itself never reads or stores a token.
 */
@Component
public class ProcessOcCliAdapter implements OcCliPort {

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
        return ProcessRunner.find("oc");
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
        ProcessRunner.Output output = ProcessRunner.run(command, null, Map.of(), timeout);
        return new OcResult(output.exitCode(), output.stdout(), output.stderr(), output.timedOut(), output.truncated());
    }
}
