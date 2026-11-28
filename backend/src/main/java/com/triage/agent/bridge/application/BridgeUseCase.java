package com.triage.agent.bridge.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.StructuredAnswer;
import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.ports.inbound.BridgeInboundPort;
import com.triage.agent.bridge.ports.outbound.CopilotBridgePort;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Sends a prompt to Copilot through the bridge and turns the reply into a replayable stream of
 * {@link PromptEvent}s: the raw chunks, any tool activity, the parsed structured answer when one
 * was asked for, and a final Done or Error.
 */
@Service
public class BridgeUseCase implements BridgeInboundPort {

    static final int MAX_PROMPT_CHARS = 20_000;
    static final int KEPT_RUNS = 50;
    /** Longest silence tolerated from the agent before the run is failed. */
    static final Duration IDLE_TIMEOUT = Duration.ofMinutes(5);

    private final CopilotBridgePort bridge;
    private final ToolbeltPort toolbelt;
    private final Clock clock;

    /** Recent runs, oldest evicted first. Each stream replays from the start for late subscribers. */
    private final Map<String, Run> runs = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Run> eldest) {
            return size() > KEPT_RUNS;
        }
    });

    private record Run(Flux<PromptEvent> events, Sinks.Empty<Void> cancel, AtomicBoolean cancelled) {
    }

    public BridgeUseCase(CopilotBridgePort bridge, ToolbeltPort toolbelt, Clock clock) {
        this.bridge = bridge;
        this.toolbelt = toolbelt;
        this.clock = clock;
    }

    @Override
    public BridgeStatus status() {
        return bridge.status();
    }

    @Override
    public List<ToolDefinition> tools() {
        return toolbelt.tools();
    }

    @Override
    public Mono<PromptAccepted> submit(PromptRequest request) {
        return Mono.fromSupplier(() -> start(request));
    }

    private PromptAccepted start(PromptRequest request) {
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            throw new IllegalArgumentException("A prompt is required.");
        }
        if (request.prompt().length() > MAX_PROMPT_CHARS) {
            throw new IllegalArgumentException("The prompt is longer than " + MAX_PROMPT_CHARS + " characters.");
        }
        if (!bridge.status().connected()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Triage Bridge is not connected. Open VS Code with the extension installed.");
        }

        String id = UUID.randomUUID().toString();
        List<ToolDefinition> tools = request.offerTools() ? toolbelt.tools() : List.of();
        String modelId = request.modelId() == null || request.modelId().isBlank() ? null : request.modelId();
        AgentRun run = new AgentRun(id, compose(request, tools), modelId, tools);

        Instant started = clock.instant();
        StringBuilder answer = new StringBuilder();
        Sinks.Empty<Void> cancel = Sinks.empty();
        AtomicBoolean cancelled = new AtomicBoolean();

        Flux<PromptEvent> events = bridge.run(run, toolbelt::call)
                .timeout(IDLE_TIMEOUT)
                .concatMap(event -> {
                    if (event instanceof PromptEvent.Chunk chunk) {
                        answer.append(chunk.text());
                    }
                    if (event instanceof PromptEvent.Done done) {
                        return finish(done, request.structured(), answer.toString(), started);
                    }
                    return Flux.just(event);
                })
                .onErrorResume(error -> Flux.just(toError(error)))
                .takeUntil(PromptEvent::isTerminal)
                .takeUntilOther(cancel.asMono())
                .concatWith(Flux.defer(() -> cancelled.get()
                        ? Flux.just(new PromptEvent.Error("cancelled", "The request was cancelled."))
                        : Flux.empty()))
                .replay()
                .autoConnect(0);

        runs.put(id, new Run(events, cancel, cancelled));
        return new PromptAccepted(id);
    }

    @Override
    public Flux<PromptEvent> events(String id) {
        Run run = runs.get(id);
        return run != null ? run.events()
                : Flux.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown prompt: " + id));
    }

    @Override
    public Mono<Void> cancel(String id) {
        return Mono.fromRunnable(() -> {
            Run run = runs.get(id);
            if (run != null && run.cancelled().compareAndSet(false, true)) {
                run.cancel().tryEmitEmpty();
            }
        });
    }

    /** The exact text sent to the model: tool hint, the person's prompt, then the answer contract. */
    static String compose(PromptRequest request, List<ToolDefinition> tools) {
        StringBuilder text = new StringBuilder();
        if (!tools.isEmpty()) {
            text.append("You can call these tools to gather evidence before you answer: ")
                    .append(String.join(", ", tools.stream().map(ToolDefinition::name).toList()))
                    .append(". Call one when its output would help.\n\n");
        }
        text.append(request.prompt().strip());
        if (request.structured()) {
            text.append("\n\n").append(StructuredAnswer.INSTRUCTION);
        }
        return text.toString();
    }

    private Flux<PromptEvent> finish(PromptEvent.Done done, boolean structured, String answer, Instant started) {
        PromptEvent.Done timed = new PromptEvent.Done(done.model(), done.toolRounds(),
                Duration.between(started, clock.instant()).toMillis());
        if (!structured) {
            return Flux.just(timed);
        }
        try {
            StructuredAnswer parsed = StructuredAnswer.parse(answer);
            return Flux.just(new PromptEvent.Parsed(parsed.diagnosis(), parsed.confidence()), timed);
        } catch (IllegalArgumentException e) {
            return Flux.just(new PromptEvent.ParseError(e.getMessage()), timed);
        }
    }

    private static PromptEvent.Error toError(Throwable error) {
        if (error instanceof TimeoutException) {
            return new PromptEvent.Error("timeout",
                    "No reply from VS Code for " + IDLE_TIMEOUT.toMinutes() + " minutes.");
        }
        return new PromptEvent.Error("bridge_error",
                error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }
}
