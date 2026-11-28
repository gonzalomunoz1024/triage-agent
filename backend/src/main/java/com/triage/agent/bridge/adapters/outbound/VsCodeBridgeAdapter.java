package com.triage.agent.bridge.adapters.outbound;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.ModelInfo;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.ports.outbound.CopilotBridgePort;
import com.triage.agent.config.BridgeToken;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;

/**
 * Copilot through the Triage Bridge extension. The extension dials in to {@code /ws/bridge}
 * (VS Code opens no port), so this class is both the WebSocket endpoint and the outbound port.
 *
 * <p>Wire protocol: JSON text frames, mirrored in {@code triage-bridge/src/protocol.ts}.
 * Each VS Code window runs its own copy of the extension and keeps its own connection; prompts go
 * to the window that has been connected longest.
 */
@Slf4j
@Component
public class VsCodeBridgeAdapter implements CopilotBridgePort, WebSocketHandler {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };
    /** Sinks are fed from several threads (socket, tool results); retry briefly instead of failing. */
    private static final Sinks.EmitFailureHandler RETRY = Sinks.EmitFailureHandler.busyLooping(Duration.ofSeconds(1));

    private final ObjectMapper mapper;
    private final Clock clock;
    private final String pairingTokenFile;
    private final List<Connection> connections = new CopyOnWriteArrayList<>();
    private final Map<String, ActiveRun> runs = new ConcurrentHashMap<>();

    public VsCodeBridgeAdapter(ObjectMapper mapper, Clock clock, BridgeToken token) {
        this.mapper = mapper;
        this.clock = clock;
        this.pairingTokenFile = token.file().toString();
    }

    private static final class Connection {
        final String id;
        final Instant since;
        final Sinks.Many<String> outbound = Sinks.many().unicast().onBackpressureBuffer();
        volatile boolean ready;
        volatile Map<String, Object> environment = Map.of();
        volatile List<ModelInfo> models = List.of();

        Connection(String id, Instant since) {
            this.id = id;
            this.since = since;
        }
    }

    private record ActiveRun(Connection connection, Sinks.Many<PromptEvent> sink,
            BiFunction<String, Map<String, Object>, Mono<ToolOutput>> tools) {
    }

    // ── outbound port ────────────────────────────────────────────────────────

    @Override
    public BridgeStatus status() {
        Connection primary = primary();
        if (primary == null) {
            return BridgeStatus.offline(pairingTokenFile);
        }
        boolean testMode = Boolean.TRUE.equals(primary.environment.get("fake"));
        return new BridgeStatus(true, connections.size(), primary.since, testMode, primary.environment,
                primary.models, pairingTokenFile);
    }

    @Override
    public Flux<PromptEvent> run(AgentRun run, BiFunction<String, Map<String, Object>, Mono<ToolOutput>> toolExecutor) {
        return Flux.defer(() -> {
            Connection connection = primary();
            if (connection == null) {
                return Flux.just(new PromptEvent.Error("bridge_offline", "Triage Bridge is not connected."));
            }
            Sinks.Many<PromptEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
            runs.put(run.id(), new ActiveRun(connection, sink, toolExecutor));

            Map<String, Object> message = new LinkedHashMap<>();
            message.put("type", "prompt");
            message.put("id", run.id());
            message.put("prompt", run.prompt());
            if (run.modelId() != null) {
                message.put("modelId", run.modelId());
            }
            if (!run.tools().isEmpty()) {
                message.put("tools", run.tools());
                message.put("maxToolRounds", run.maxToolRounds());
            }
            send(connection, message);

            return sink.asFlux().doFinally(signal -> {
                // still registered means the run did not finish by itself: tell VS Code to stop
                if (runs.remove(run.id()) != null && signal == SignalType.CANCEL) {
                    send(connection, Map.of("type", "cancel", "id", run.id()));
                }
            });
        });
    }

    // ── WebSocket endpoint ───────────────────────────────────────────────────

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        Connection connection = new Connection(session.getId(), clock.instant());
        connections.add(connection);
        log.info("bridge connected session={} windows={}", connection.id, connections.size());

        Mono<Void> inbound = session.receive()
                .map(WebSocketMessage::getPayloadAsText)
                .doOnNext(text -> onMessage(connection, text))
                .then()
                .doFinally(signal -> disconnect(connection));
        Mono<Void> outbound = session.send(connection.outbound.asFlux().map(session::textMessage));
        return Mono.when(inbound, outbound);
    }

    private void disconnect(Connection connection) {
        connections.remove(connection);
        connection.outbound.tryEmitComplete();
        log.info("bridge disconnected session={} windows={}", connection.id, connections.size());
        runs.forEach((id, run) -> {
            if (run.connection() == connection) {
                finish(id, new PromptEvent.Error("bridge_disconnected",
                        "VS Code disconnected before the answer was complete."));
            }
        });
    }

    private void onMessage(Connection connection, String text) {
        try {
            JsonNode node = mapper.readTree(text);
            String id = node.path("id").asText();
            switch (node.path("type").asText()) {
                case "hello" -> {
                    connection.environment = mapper.convertValue(node.path("environment"), MAP);
                    connection.models = readModels(node.path("models"));
                    connection.ready = true;
                    log.info("bridge hello session={} models={} environment={}", connection.id,
                            connection.models.size(), connection.environment);
                }
                case "models" -> connection.models = readModels(node.path("models"));
                case "chunk" -> emit(id, new PromptEvent.Chunk(node.path("text").asText()));
                case "tool_call" -> onToolCall(connection, id, node);
                case "done" -> finish(id, new PromptEvent.Done(node.path("model").path("name").asText(),
                        node.path("toolRounds").asInt(), null));
                case "error" -> finish(id,
                        new PromptEvent.Error(node.path("code").asText("bridge_error"), node.path("message").asText()));
                default -> log.debug("ignored bridge message type={}", node.path("type").asText());
            }
        } catch (Exception e) {
            // one bad frame must not take the connection down
            log.warn("could not handle a bridge message session={}", connection.id, e);
        }
    }

    private void onToolCall(Connection connection, String id, JsonNode node) {
        ActiveRun run = runs.get(id);
        if (run == null) {
            return;
        }
        String callId = node.path("callId").asText();
        String name = node.path("name").asText();
        Map<String, Object> input = node.path("input").isObject()
                ? mapper.convertValue(node.path("input"), MAP)
                : Map.of();
        emit(id, new PromptEvent.ToolCall(callId, name, input));

        Mono.defer(() -> run.tools().apply(name, input))
                .defaultIfEmpty(ToolOutput.ok(""))
                .onErrorResume(error -> Mono.just(ToolOutput.failed("Tool " + name + " failed: " + error.getMessage())))
                .subscribe(output -> {
                    emit(id, new PromptEvent.ToolResult(callId, name, output.content(), output.outcome()));
                    send(connection,
                            Map.of("type", "tool_result", "id", id, "callId", callId, "content", output.content()));
                });
    }

    private List<ModelInfo> readModels(JsonNode array) {
        List<ModelInfo> models = new ArrayList<>();
        for (JsonNode model : array) {
            models.add(new ModelInfo(model.path("id").asText(), model.path("name").asText(),
                    model.path("vendor").asText(), model.path("family").asText(),
                    model.path("version").asText(), model.path("maxInputTokens").asInt()));
        }
        return List.copyOf(models);
    }

    /** The longest-connected window that has introduced itself. */
    private Connection primary() {
        for (Connection connection : connections) {
            if (connection.ready) {
                return connection;
            }
        }
        return null;
    }

    private void emit(String id, PromptEvent event) {
        ActiveRun run = runs.get(id);
        if (run != null) {
            run.sink().emitNext(event, RETRY);
        }
    }

    private void finish(String id, PromptEvent terminal) {
        ActiveRun run = runs.remove(id);
        if (run != null) {
            run.sink().emitNext(terminal, RETRY);
            run.sink().emitComplete(RETRY);
        }
    }

    private void send(Connection connection, Map<String, Object> message) {
        try {
            connection.outbound.emitNext(mapper.writeValueAsString(message), RETRY);
        } catch (Exception e) {
            log.warn("could not send to bridge session={}", connection.id, e);
        }
    }
}
