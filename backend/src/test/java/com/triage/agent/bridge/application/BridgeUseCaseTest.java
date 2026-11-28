package com.triage.agent.bridge.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.ports.outbound.CopilotBridgePort;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class BridgeUseCaseTest {

    private static final ToolDefinition LOGS = new ToolDefinition("get_pod_logs", "logs", Map.of("type", "object"));

    private StubBridge bridge;
    private TickingClock clock;
    private BridgeUseCase useCase;

    @BeforeEach
    void setUp() {
        bridge = new StubBridge();
        clock = new TickingClock();
        ToolbeltPort toolbelt = new ToolbeltPort() {
            @Override
            public String id() {
                return "sample";
            }

            @Override
            public String label() {
                return "Sample";
            }

            @Override
            public String description() {
                return "A sample tool.";
            }

            @Override
            public List<ToolDefinition> tools() {
                return List.of(LOGS);
            }

            @Override
            public int maxToolRounds() {
                return 5;
            }

            @Override
            public Mono<ToolOutput> call(String name, Map<String, Object> input) {
                return Mono.just(ToolOutput.ok("log line"));
            }
        };
        useCase = new BridgeUseCase(bridge, List.of(toolbelt), clock);
    }

    @Test
    void streamsChunksThenDoneWithDuration() {
        bridge.reply = Flux.just(new PromptEvent.Chunk("Hello "), new PromptEvent.Chunk("there"),
                new PromptEvent.Done("GPT-4o", 0, null));

        String id = useCase.submit(new PromptRequest("say hi", null, false, null)).block().id();

        StepVerifier.create(useCase.events(id))
                .expectNext(new PromptEvent.Chunk("Hello "), new PromptEvent.Chunk("there"))
                .expectNext(new PromptEvent.Done("GPT-4o", 0, 1500L))
                .verifyComplete();
        assertThat(bridge.lastRun.prompt()).isEqualTo("say hi");
        assertThat(bridge.lastRun.tools()).isEmpty();
        assertThat(bridge.lastRun.modelId()).isNull();
    }

    @Test
    void replaysTheWholeRunToALateSubscriber() {
        bridge.reply = Flux.just(new PromptEvent.Chunk("a"), new PromptEvent.Done("m", 0, null));
        String id = useCase.submit(new PromptRequest("p", "", false, null)).block().id();

        StepVerifier.create(useCase.events(id)).expectNextCount(2).verifyComplete();
        StepVerifier.create(useCase.events(id)).expectNextCount(2).verifyComplete();
    }

    @Test
    void parsesAStructuredAnswerBeforeDone() {
        bridge.reply = Flux.just(new PromptEvent.Chunk("{\"diagnosis\": \"pricing down\","),
                new PromptEvent.Chunk(" \"confidence\": 64}"), new PromptEvent.Done("m", 0, null));

        String id = useCase.submit(new PromptRequest("why?", "model-1", true, null)).block().id();

        StepVerifier.create(useCase.events(id).skip(2))
                .expectNext(new PromptEvent.Parsed("pricing down", 64))
                .expectNextMatches(event -> event instanceof PromptEvent.Done)
                .verifyComplete();
        assertThat(bridge.lastRun.prompt()).startsWith("why?").contains("\"diagnosis\"");
        assertThat(bridge.lastRun.modelId()).isEqualTo("model-1");
    }

    @Test
    void reportsAStructuredAnswerThatDoesNotParse() {
        bridge.reply = Flux.just(new PromptEvent.Chunk("I think pricing is down."), new PromptEvent.Done("m", 0, null));

        String id = useCase.submit(new PromptRequest("why?", null, true, null)).block().id();

        StepVerifier.create(useCase.events(id).skip(1))
                .expectNextMatches(event -> event instanceof PromptEvent.ParseError error
                        && error.message().contains("no JSON object"))
                .expectNextMatches(event -> event instanceof PromptEvent.Done)
                .verifyComplete();
    }

    @Test
    void offersTheToolbeltAndRoutesToolCallsToIt() {
        bridge.reply = Flux.just(new PromptEvent.Done("m", 1, null));

        useCase.submit(new PromptRequest("check the pod", null, false, "sample")).block();

        assertThat(bridge.lastRun.tools()).containsExactly(LOGS);
        assertThat(bridge.lastRun.maxToolRounds()).isEqualTo(5);
        assertThat(bridge.lastRun.prompt()).contains("get_pod_logs").endsWith("check the pod");
        assertThat(bridge.lastExecutor.apply("get_pod_logs", Map.of()).block()).isEqualTo(ToolOutput.ok("log line"));
    }

    @Test
    void listsToolsetsAndRefusesAnUnknownOne() {
        assertThat(useCase.toolsets()).singleElement().satisfies(toolset -> {
            assertThat(toolset.id()).isEqualTo("sample");
            assertThat(toolset.tools()).containsExactly(LOGS);
        });
        assertThatThrownBy(() -> useCase.submit(new PromptRequest("p", null, false, "shell")).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("shell");
    }

    @Test
    void treatsNoneAsNoTools() {
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        useCase.submit(new PromptRequest("p", null, false, "none")).block();

        assertThat(bridge.lastRun.tools()).isEmpty();
        assertThat(bridge.lastRun.prompt()).isEqualTo("p");
        assertThat(bridge.lastExecutor.apply("anything", Map.of()).block().outcome()).isEqualTo(ToolOutput.FAILED);
    }

    @Test
    void turnsAgentFailuresIntoOneErrorEvent() {
        bridge.reply = Flux.concat(Flux.just(new PromptEvent.Chunk("partial")),
                Flux.error(new IllegalStateException("socket closed")));

        String id = useCase.submit(new PromptRequest("p", null, false, null)).block().id();

        StepVerifier.create(useCase.events(id))
                .expectNext(new PromptEvent.Chunk("partial"))
                .expectNext(new PromptEvent.Error("bridge_error", "socket closed"))
                .verifyComplete();
    }

    @Test
    void cancelEndsTheRunWithACancelledError() {
        bridge.reply = Flux.concat(Flux.just(new PromptEvent.Chunk("thinking")), Flux.never());
        String id = useCase.submit(new PromptRequest("p", null, false, null)).block().id();

        StepVerifier.create(useCase.events(id))
                .expectNext(new PromptEvent.Chunk("thinking"))
                .then(() -> useCase.cancel(id).block())
                .expectNext(new PromptEvent.Error("cancelled", "The request was cancelled."))
                .expectComplete()
                .verify(Duration.ofSeconds(5));
        assertThat(bridge.cancelled).isTrue();
    }

    @Test
    void refusesWhenTheBridgeIsOfflineOrThePromptIsInvalid() {
        assertThatThrownBy(() -> useCase.submit(new PromptRequest("  ", null, false, null)).block())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.submit(
                new PromptRequest("x".repeat(BridgeUseCase.MAX_PROMPT_CHARS + 1), null, false, null)).block())
                .isInstanceOf(IllegalArgumentException.class);

        bridge.connected = false;
        assertThatThrownBy(() -> useCase.submit(new PromptRequest("hello", null, false, null)).block())
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));
    }

    @Test
    void unknownPromptIdIsNotFound() {
        StepVerifier.create(useCase.events("nope"))
                .expectErrorSatisfies(error -> assertThat(((ResponseStatusException) error).getStatusCode())
                        .isEqualTo(HttpStatus.NOT_FOUND))
                .verify();
    }

    /** Records what the use case asked for and plays back a scripted reply. */
    private static final class StubBridge implements CopilotBridgePort {
        boolean connected = true;
        boolean cancelled;
        Flux<PromptEvent> reply = Flux.empty();
        AgentRun lastRun;
        BiFunction<String, Map<String, Object>, Mono<ToolOutput>> lastExecutor;

        @Override
        public BridgeStatus status() {
            return connected
                    ? new BridgeStatus(true, 1, Instant.EPOCH, false, Map.of(), List.of(), "token")
                    : BridgeStatus.offline("token");
        }

        @Override
        public Flux<PromptEvent> run(AgentRun run, BiFunction<String, Map<String, Object>, Mono<ToolOutput>> toolExecutor) {
            lastRun = run;
            lastExecutor = toolExecutor;
            return reply.doOnCancel(() -> cancelled = true);
        }
    }

    /** Advances 1.5 s every time it is read, so durations are deterministic. */
    private static final class TickingClock extends Clock {
        private Instant now = Instant.parse("2026-11-28T10:00:00Z");

        @Override
        public Instant instant() {
            Instant current = now;
            now = now.plusMillis(1500);
            return current;
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }
}
