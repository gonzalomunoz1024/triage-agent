package com.triage.agent.bridge.adapters.outbound;

import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketMessage;
import org.springframework.web.reactive.socket.WebSocketSession;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.BridgeTool;
import com.triage.agent.bridge.domain.ModelInfo;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.ports.outbound.AgentPort;
import com.triage.agent.bridge.ports.outbound.BridgePort;
import com.triage.agent.config.BridgeToken;
import com.triage.agent.config.LocalOnlyWebFilter;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;

/**
 * The agents in VS Code (GitHub Copilot, Claude), reached through the Triage Bridge extension. The
 * extension dials in to {@code /ws/bridge} (VS Code opens no port), so this class is both the
 * WebSocket endpoint and the outbound ports.
 *
 * <p>Nothing here depends on which agent answers: a prompt names its agent, and the extension
 * hands it to that agent's gateway. Every agent's tool calls come back the same way.
 *
 * <p>Wire protocol: JSON text frames, mirrored in {@code triage-bridge/src/protocol.ts}.
 * Each VS Code window runs its own copy of the extension and keeps its own connection; prompts go
 * to the window that has been connected longest.
 */
@Slf4j
@Component
public class VsCodeBridgeAdapter implements AgentPort, BridgePort, WebSocketHandler {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };
    /** Sinks are fed from several threads (socket, tool results); retry briefly instead of failing. */
    private static final Sinks.EmitFailureHandler RETRY = Sinks.EmitFailureHandler.busyLooping(Duration.ofSeconds(1));

    private final ObjectMapper mapper;
    private final Clock clock;
    /** Longer than the longest command the extension allows, so its own timeout answers first. */
    static final Duration REMOTE_TOOL_TIMEOUT = Duration.ofMinutes(12);

    private final String pairingTokenFile;
    private final BridgeToken token;
    private final List<Connection> connections = new CopyOnWriteArrayList<>();
    private final Map<String, ActiveRun> runs = new ConcurrentHashMap<>();
    /** Tool calls handed to VS Code and not answered yet, by run id and call id. */
    private final Map<String, Invocation> invocations = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    public VsCodeBridgeAdapter(ObjectMapper mapper, Clock clock, BridgeToken token) {
        this.mapper = mapper;
        this.clock = clock;
        this.token = token;
        this.pairingTokenFile = token.file().toString();
    }

    private static final class Connection {
        final String id;
        final Instant since;
        final Sinks.Many<String> outbound = Sinks.many().unicast().onBackpressureBuffer();
        volatile boolean ready;
        volatile Map<String, Object> environment = Map.of();
        /** Copilot's models as an extension from before the agent list reports them. */
        volatile List<ModelInfo> models = List.of();
        /** The extension's own account of its agents; null from an extension that does not give one. */
        volatile List<AgentInfo> agents;
        volatile List<BridgeTool> tools = List.of();
        /** Null for an extension up to 0.0.2, which talks in the clear and is given no tool work. */
        final SealedChannel channel;

        Connection(String id, Instant since, SealedChannel channel) {
            this.id = id;
            this.since = since;
            this.channel = channel;
        }
    }

    private record ActiveRun(Connection connection, Sinks.Many<PromptEvent> sink, ToolExecutor tools) {
    }

    private record Invocation(Connection connection, Sinks.One<ToolOutput> result) {
    }

    // ── outbound ports ───────────────────────────────────────────────────────

    @Override
    public BridgeStatus status() {
        Connection primary = primary();
        if (primary == null) {
            return BridgeStatus.offline(pairingTokenFile);
        }
        boolean testMode = Boolean.TRUE.equals(primary.environment.get("fake"));
        return new BridgeStatus(true, connections.size(), primary.since, testMode, primary.environment,
                List.of(), pairingTokenFile);
    }

    @Override
    public List<AgentInfo> agents() {
        Connection primary = primary();
        return primary == null ? BridgeAgents.offline() : agentsOf(primary);
    }

    private static List<AgentInfo> agentsOf(Connection connection) {
        List<AgentInfo> reported = connection.agents;
        return reported != null ? reported : BridgeAgents.beforeAgentList(connection.models);
    }

    @Override
    public void refreshAgents() {
        Connection primary = primary();
        if (primary != null) {
            send(primary, Map.of("type", "list_agents"));
        }
    }

    @Override
    public List<BridgeTool> tools() {
        Connection primary = primary();
        return primary == null ? List.of() : primary.tools;
    }

    @Override
    public Flux<PromptEvent> run(AgentRun run, ToolExecutor toolExecutor) {
        return Flux.defer(() -> {
            Connection connection = primary();
            if (connection == null) {
                return Flux.just(new PromptEvent.Error("bridge_offline", "Triage Bridge is not connected."));
            }
            // an extension that does not know the agent would hand the prompt to another one
            if (agentsOf(connection).stream().noneMatch(agent -> agent.id().equals(run.agent()) && agent.available())) {
                return Flux.just(new PromptEvent.Error("agent_unavailable",
                        "The connected VS Code window cannot run a prompt with the agent " + run.agent() + " right now."));
            }
            Sinks.Many<PromptEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
            runs.put(run.id(), new ActiveRun(connection, sink, toolExecutor));

            Map<String, Object> message = new LinkedHashMap<>();
            message.put("type", "prompt");
            message.put("id", run.id());
            message.put("agent", run.agent());
            message.put("prompt", run.prompt());
            if (run.modelId() != null) {
                message.put("modelId", run.modelId());
            }
            if (run.session() != null) {
                message.put("session", run.session());
            }
            if (!run.history().isEmpty()) {
                message.put("history", run.history());
            }
            if (!run.images().isEmpty()) {
                // files on this machine: the extension reads them and shows them to a model that takes pictures
                message.put("images", run.images());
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
        // LocalOnlyWebFilter has already checked the proof (or, for an old extension, the token)
        String clientNonce = session.getHandshakeInfo().getHeaders().getFirst(LocalOnlyWebFilter.NONCE_HEADER);
        String serverNonce = BridgeToken.isNonce(clientNonce) ? newNonce() : null;
        SealedChannel channel = serverNonce == null ? null
                : SealedChannel.forApp(token.sessionKey(clientNonce, serverNonce));
        Connection connection = new Connection(session.getId(), clock.instant(), channel);
        connections.add(connection);
        log.info("bridge connected session={} windows={} sealed={}", connection.id, connections.size(), channel != null);

        Mono<Void> inbound = session.receive()
                .map(WebSocketMessage::getPayloadAsText)
                .handle((String frame, reactor.core.publisher.SynchronousSink<String> sink) -> {
                    if (channel == null) {
                        sink.next(frame);
                        return;
                    }
                    try {
                        sink.next(channel.open(frame));
                    } catch (GeneralSecurityException e) {
                        // not from the extension that made this connection: drop the connection
                        sink.error(new IllegalStateException("a bridge frame failed its integrity check", e));
                    }
                })
                .doOnNext(text -> onMessage(connection, text))
                .doOnError(error -> log.warn("bridge connection closed session={}: {}", connection.id, error.getMessage()))
                .onErrorComplete()
                .then()
                .doFinally(signal -> disconnect(connection));

        Flux<String> frames = connection.outbound.asFlux();
        if (channel != null) {
            // the welcome goes first and in the clear; it is what lets the extension derive the key
            String welcome = toJson(Map.of("type", "welcome", "nonce", serverNonce,
                    "proof", token.appProof(clientNonce, serverNonce)));
            frames = Flux.concat(Mono.just(welcome), frames.map(channel::seal));
        }
        Mono<Void> outbound = session.send(frames.map(session::textMessage));
        // when either direction ends, the connection is over
        return Mono.firstWithSignal(inbound, outbound);
    }

    private String newNonce() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private String toJson(Map<String, Object> message) {
        try {
            return mapper.writeValueAsString(message);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void disconnect(Connection connection) {
        connections.remove(connection);
        connection.outbound.tryEmitComplete();
        log.info("bridge disconnected session={} windows={}", connection.id, connections.size());
        invocations.forEach((key, invocation) -> {
            if (invocation.connection() == connection && invocations.remove(key, invocation)) {
                invocation.result().tryEmitValue(ToolOutput.failed("VS Code disconnected before the tool finished."));
            }
        });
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
                    connection.models = BridgeAgents.readModels(node.path("models"));
                    connection.agents = node.path("agents").isArray() ? BridgeAgents.read(node.path("agents"), mapper) : null;
                    connection.ready = true;
                    log.info("bridge hello session={} agents={} environment={}", connection.id,
                            brief(agentsOf(connection)), connection.environment);
                }
                case "models" -> connection.models = BridgeAgents.readModels(node.path("models"));
                case "agents" -> {
                    connection.agents = BridgeAgents.read(node.path("agents"), mapper);
                    log.info("bridge agents session={} agents={}", connection.id, brief(connection.agents));
                }
                case "tools" -> {
                    if (connection.channel == null) {
                        // tool work only goes over a sealed connection
                        return;
                    }
                    connection.tools = readTools(node.path("tools"));
                    log.info("bridge tools session={} count={}", connection.id, connection.tools.size());
                }
                case "tool_output" -> {
                    Invocation invocation = invocations.remove(invocationKey(id, node.path("callId").asText()));
                    if (invocation != null) {
                        String content = node.path("content").asText("");
                        invocation.result().tryEmitValue(node.path("failed").asBoolean(false)
                                ? ToolOutput.failed(content)
                                : ToolOutput.ok(content));
                    }
                }
                case "chunk" -> emit(id, new PromptEvent.Chunk(node.path("text").asText()));
                // the agent is at work with nothing to show yet
                case "alive" -> emit(id, new PromptEvent.KeepAlive());
                case "tool_call" -> onToolCall(connection, id, node);
                case "done" -> finish(id, new PromptEvent.Done(node.path("model").path("name").asText(),
                        node.path("toolRounds").asInt(), null, node.path("session").asText(null)));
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

        ToolContext context = new ToolContext() {
            @Override
            public void emit(PromptEvent event) {
                VsCodeBridgeAdapter.this.emit(id, event);
            }

            @Override
            public Mono<ToolOutput> invokeRemote(String tool, Map<String, Object> toolInput) {
                return invoke(connection, id, callId, tool, toolInput);
            }
        };
        Mono.defer(() -> run.tools().execute(callId, name, input, context))
                .defaultIfEmpty(ToolOutput.ok(""))
                .onErrorResume(error -> Mono.just(ToolOutput.failed("Tool " + name + " failed: " + error.getMessage())))
                .subscribe(output -> {
                    emit(id, new PromptEvent.ToolResult(callId, name, output.content(), output.outcome()));
                    send(connection,
                            Map.of("type", "tool_result", "id", id, "callId", callId, "content", output.content()));
                });
    }

    /** Asks the window that runs prompt {@code runId} to run one of its tools and waits for the answer. */
    private Mono<ToolOutput> invoke(Connection connection, String runId, String callId, String name,
            Map<String, Object> input) {
        return Mono.defer(() -> {
            if (connection.channel == null) {
                return Mono.just(ToolOutput.failed("This Triage Bridge is too old to run tools. Install the current .vsix."));
            }
            String key = invocationKey(runId, callId);
            Sinks.One<ToolOutput> result = Sinks.one();
            Invocation invocation = new Invocation(connection, result);
            invocations.put(key, invocation);
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("type", "invoke_tool");
            message.put("id", runId);
            message.put("callId", callId);
            message.put("name", name);
            message.put("input", input == null ? Map.of() : input);
            send(connection, message);
            return result.asMono()
                    .timeout(REMOTE_TOOL_TIMEOUT, Mono.fromSupplier(() -> ToolOutput.failed(
                            "No result from VS Code after " + REMOTE_TOOL_TIMEOUT.toMinutes() + " minutes.")))
                    .doFinally(signal -> invocations.remove(key, invocation));
        });
    }

    private static String invocationKey(String runId, String callId) {
        return runId + "/" + callId;
    }

    private List<BridgeTool> readTools(JsonNode array) {
        List<BridgeTool> tools = new ArrayList<>();
        for (JsonNode tool : array) {
            String name = tool.path("name").asText("");
            if (name.isEmpty()) {
                continue;
            }
            Map<String, Object> schema = tool.path("inputSchema").isObject()
                    ? mapper.convertValue(tool.path("inputSchema"), MAP)
                    : Map.of("type", "object");
            List<String> tags = new ArrayList<>();
            tool.path("tags").forEach(tag -> tags.add(tag.asText()));
            tools.add(new BridgeTool(name, tool.path("description").asText(""), schema,
                    tool.path("source").asText("vscode"), List.copyOf(tags)));
        }
        return List.copyOf(tools);
    }

    /** Each agent and whether it can take a prompt, for the log. */
    private static String brief(List<AgentInfo> agents) {
        return agents.stream()
                .map(agent -> agent.id() + (agent.available() ? "(" + agent.models().size() + " models)" : "(unavailable)"))
                .toList().toString();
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
