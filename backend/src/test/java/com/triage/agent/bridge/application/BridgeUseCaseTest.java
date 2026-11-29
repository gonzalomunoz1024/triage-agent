package com.triage.agent.bridge.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.BridgeTool;
import com.triage.agent.bridge.domain.ModelInfo;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.bridge.domain.Toolset;
import com.triage.agent.bridge.domain.VsCodeToolPolicy;
import com.triage.agent.bridge.ports.outbound.AgentPort;
import com.triage.agent.bridge.ports.outbound.AgentPort.ToolContext;
import com.triage.agent.bridge.ports.outbound.AgentPort.ToolExecutor;
import com.triage.agent.bridge.ports.outbound.BridgePort;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

class BridgeUseCaseTest {

    private static final ToolDefinition LOGS = new ToolDefinition("get_pod_logs", "logs", Map.of("type", "object"));

    private StubBridge bridge;
    private TickingClock clock;
    private BridgeUseCase useCase;
    /** Where shell commands start; null means the app has no folder to offer. */
    private String workFolder;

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
        useCase = new BridgeUseCase(List.of(bridge), bridge, List.of(toolbelt), () -> workFolder, clock);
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
    void sendsThePromptToTheAgentItNamesAndToTheFirstOneOtherwise() {
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        useCase.submit(new PromptRequest("p", null, false, null)).block();
        assertThat(bridge.lastRun.agent()).isEqualTo("copilot");

        useCase.submit(new PromptRequest("p", "opus", false, null).withAgent("claude")).block();
        assertThat(bridge.lastRun.agent()).isEqualTo("claude");
        assertThat(bridge.lastRun.modelId()).isEqualTo("opus");
    }

    @Test
    void everyAgentGetsTheSameToolsAndTheSameApprovalRules() {
        bridge.tools = List.of(new BridgeTool(VsCodeToolPolicy.RUN_COMMAND, "run", Map.of("type", "object"), "bridge", List.of()));
        bridge.goLive();
        String id = useCase.submit(new PromptRequest("look around", null, false, BridgeUseCase.VSCODE_TOOLSET, false,
                List.of(VsCodeToolPolicy.RUN_COMMAND)).withAgent("claude")).block().id();
        List<PromptEvent> events = new CopyOnWriteArrayList<>();
        useCase.events(id).subscribe(events::add);

        bridge.callTool("toolu_1", VsCodeToolPolicy.RUN_COMMAND, Map.of("command", "rm -rf build"));

        assertThat(bridge.lastRun.agent()).isEqualTo("claude");
        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name).containsExactly(VsCodeToolPolicy.RUN_COMMAND);
        assertThat(single(events, PromptEvent.ApprovalRequested.class).callId()).isEqualTo("toolu_1");
        assertThat(bridge.remoteCalls).isEmpty();

        useCase.decide(id, "toolu_1", true).block();
        assertThat(bridge.remoteCalls).containsExactly(VsCodeToolPolicy.RUN_COMMAND);
    }

    @Test
    void refusesAnAgentThatIsUnknownOrNotAvailableWithItsOwnReason() {
        assertThatThrownBy(() -> useCase.submit(new PromptRequest("p", null, false, null).withAgent("devin")).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("devin");

        bridge.claudeProblem = "Claude Code is not signed in.";
        assertThatThrownBy(() -> useCase.submit(new PromptRequest("p", null, false, null).withAgent("claude")).block())
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getReason()).isEqualTo("Claude Code is not signed in.");
                });
        // the other agent is not affected
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));
        assertThat(useCase.submit(new PromptRequest("p", null, false, null)).block().id()).isNotBlank();
    }

    @Test
    void statusListsTheAgentsAndAsksThemAgainOnRequest() {
        assertThat(useCase.status().connected()).isTrue();
        assertThat(useCase.status().agents()).extracting(AgentInfo::id).containsExactly("copilot", "claude");
        assertThat(useCase.status().agents().get(0).models()).extracting(ModelInfo::id).containsExactly("gpt");

        useCase.refreshAgents().block();
        assertThat(bridge.refreshes).isEqualTo(1);
    }

    @Test
    void doneKeepsTheAgentsConversationId() {
        bridge.reply = Flux.just(new PromptEvent.Done("Claude Code · opus", 2, null, "session-1"));

        String id = useCase.submit(new PromptRequest("p", null, false, null).withAgent("claude")).block().id();

        StepVerifier.create(useCase.events(id))
                .expectNext(new PromptEvent.Done("Claude Code · opus", 2, 1500L, "session-1"))
                .verifyComplete();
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
        assertThat(bridge.lastRun.prompt()).contains("get_pod_logs").endsWith("\n\nThe user's request:\ncheck the pod");
        assertThat(bridge.lastExecutor.execute("c1", "get_pod_logs", Map.of(), bridge.context("c1")).block())
                .isEqualTo(ToolOutput.ok("log line"));
        assertThat(bridge.remoteCalls).isEmpty();
    }

    @Test
    void listsToolsetsAndRefusesAnUnknownOne() {
        assertThat(useCase.toolsets()).extracting(Toolset::id).containsExactly("all", "sample");
        assertThat(useCase.toolsets().get(1).tools()).containsExactly(LOGS);
        assertThatThrownBy(() -> useCase.submit(new PromptRequest("p", null, false, "shell")).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("shell");
    }

    @Test
    void treatsNoneAsNoTools() {
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        useCase.submit(new PromptRequest("p", null, false, "none")).block();

        assertThat(bridge.lastRun.tools()).isEmpty();
        assertThat(bridge.lastRun.prompt()).isEqualTo("p");
        assertThat(bridge.lastExecutor.execute("c1", "anything", Map.of(), bridge.context("c1")).block().outcome())
                .isEqualTo(ToolOutput.FAILED);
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

    // ── VS Code's tools, approvals and auto-run ──────────────────────────────

    private static final BridgeTool RUN = new BridgeTool(VsCodeToolPolicy.RUN_COMMAND, "Runs a shell command.",
            Map.of("type", "object"), "bridge", List.of());
    private static final BridgeTool READ = new BridgeTool("copilot_readFile", "Reads a file.", Map.of("type", "object"),
            "vscode", List.of());
    /** A tool another extension added to VS Code: it works wherever it is called from. */
    private static final BridgeTool CREATE = new BridgeTool("jira_create_issue", "Opens a ticket.",
            Map.of("type", "object"), "vscode", List.of());

    private static PromptRequest vsCode(boolean autoRun, List<String> tools) {
        return new PromptRequest("look around", null, false, BridgeUseCase.VSCODE_TOOLSET, autoRun, tools);
    }

    private static Map<String, Object> command(String line) {
        return Map.of("command", line);
    }

    @Test
    void listsVsCodeToolsOnlyWhenTheBridgeOffersSome() {
        assertThat(useCase.toolsets()).extracting(Toolset::id).containsExactly("all", "sample");

        bridge.tools = List.of(RUN, READ, CREATE);

        Toolset vsCode = useCase.toolsets().get(2);
        assertThat(vsCode.id()).isEqualTo("vscode");
        assertThat(vsCode.approvals()).isTrue();
        assertThat(vsCode.choices()).extracting("name", "source", "approval", "selected").containsExactly(
                org.assertj.core.groups.Tuple.tuple("triage_run_command", "bridge", ToolRisk.ASK, true),
                org.assertj.core.groups.Tuple.tuple("copilot_readFile", "vscode", ToolRisk.NONE, true),
                org.assertj.core.groups.Tuple.tuple("jira_create_issue", "vscode", ToolRisk.ASK, false));
    }

    @Test
    void offersTheDefaultSelectionOrThePersonsOwn() {
        bridge.tools = List.of(RUN, READ, CREATE);
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        useCase.submit(vsCode(false, null)).block();
        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name)
                .containsExactly("triage_run_command", "copilot_readFile");
        assertThat(bridge.lastRun.maxToolRounds()).isEqualTo(BridgeUseCase.VSCODE_TOOL_ROUNDS);
        assertThat(bridge.lastRun.prompt()).contains("triage_run_command").contains("DENIED").endsWith("look around");

        useCase.submit(vsCode(false, List.of("jira_create_issue", "not_registered"))).block();
        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name).containsExactly("jira_create_issue");
    }

    @Test
    void refusesVsCodeToolsWhenThereAreNoneOrTheChoiceIsUnusable() {
        assertThatThrownBy(() -> useCase.submit(vsCode(false, null)).block())
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        bridge.tools = List.of(RUN, READ);
        assertThatThrownBy(() -> useCase.submit(vsCode(false, List.of())).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least one");

        List<BridgeTool> many = new ArrayList<>();
        for (int i = 0; i <= VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT; i++) {
            many.add(new BridgeTool("tool_" + i, "", Map.of(), "vscode", List.of()));
        }
        bridge.tools = many;
        assertThatThrownBy(() -> useCase.submit(vsCode(false, many.stream().map(BridgeTool::name).toList())).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at most");
    }

    @Test
    void aReadOnlyToolRunsInVsCodeWithoutAskingAndItsOutputIsRedacted() {
        bridge.tools = List.of(RUN, READ);
        bridge.remoteReply = ToolOutput.ok("db.password=hunter2-very-secret\nservice.name=checkout");
        String id = startLive(vsCode(false, null));

        bridge.callTool("c1", "copilot_readFile", Map.of("filePath", "application.properties"));
        bridge.finish();

        List<PromptEvent> events = useCase.events(id).collectList().block(Duration.ofSeconds(5));
        assertThat(events).noneMatch(event -> event instanceof PromptEvent.ApprovalRequested);
        PromptEvent.ToolResult result = single(events, PromptEvent.ToolResult.class);
        assertThat(result.outcome()).isEqualTo(ToolOutput.OK);
        assertThat(result.output()).contains("service.name=checkout").doesNotContain("hunter2");
        assertThat(bridge.remoteCalls).containsExactly("copilot_readFile");
    }

    @Test
    void aCommandWaitsForApprovalAndRunsOnceApproved() {
        bridge.tools = List.of(RUN, READ);
        bridge.remoteReply = ToolOutput.ok("$ git status\nnothing to commit");
        String id = startLive(vsCode(false, null));

        bridge.callTool("c1", VsCodeToolPolicy.RUN_COMMAND, command("git status"));

        StepVerifier.create(useCase.events(id))
                .expectNext(new PromptEvent.ToolCall("c1", VsCodeToolPolicy.RUN_COMMAND, command("git status")))
                .expectNext(new PromptEvent.ApprovalRequested("c1", ToolRisk.ASK, "It runs a command on your Mac"))
                .then(() -> assertThat(bridge.remoteCalls).as("nothing runs before the answer").isEmpty())
                .then(() -> useCase.decide(id, "c1", true).block())
                .expectNext(new PromptEvent.ApprovalResolved("c1", true, "you"))
                .expectNext(new PromptEvent.ToolResult("c1", VsCodeToolPolicy.RUN_COMMAND,
                        "$ git status\nnothing to commit", ToolOutput.OK))
                .then(bridge::finish)
                .expectNextMatches(event -> event instanceof PromptEvent.Done)
                .expectComplete()
                .verify(Duration.ofSeconds(5));
        assertThat(bridge.remoteCalls).containsExactly(VsCodeToolPolicy.RUN_COMMAND);
    }

    @Test
    void aDeniedCommandNeverRunsAndTheModelIsTold() {
        bridge.tools = List.of(RUN);
        String id = startLive(vsCode(false, null));

        bridge.callTool("c1", VsCodeToolPolicy.RUN_COMMAND, command("mvn clean install"));
        useCase.decide(id, "c1", false).block();
        bridge.finish();

        List<PromptEvent> events = useCase.events(id).collectList().block(Duration.ofSeconds(5));
        assertThat(events).contains(new PromptEvent.ApprovalResolved("c1", false, "you"));
        PromptEvent.ToolResult result = single(events, PromptEvent.ToolResult.class);
        assertThat(result.outcome()).isEqualTo(ToolOutput.DENIED);
        assertThat(result.output()).startsWith("DENIED");
        assertThat(bridge.remoteCalls).isEmpty();
    }

    @Test
    void autoRunApprovesAnOrdinaryCommandWithoutAsking() {
        bridge.tools = List.of(RUN);
        bridge.remoteReply = ToolOutput.ok("ok");
        String id = startLive(vsCode(true, null));

        bridge.callTool("c1", VsCodeToolPolicy.RUN_COMMAND, command("oc get pods -n demo"));
        bridge.finish();

        List<PromptEvent> events = useCase.events(id).collectList().block(Duration.ofSeconds(5));
        assertThat(events).noneMatch(event -> event instanceof PromptEvent.ApprovalRequested);
        assertThat(events).contains(new PromptEvent.ApprovalResolved("c1", true, "auto_run"));
        assertThat(bridge.remoteCalls).containsExactly(VsCodeToolPolicy.RUN_COMMAND);
    }

    @Test
    void autoRunStillAsksBeforeARiskyCommand() {
        bridge.tools = List.of(RUN);
        bridge.remoteReply = ToolOutput.ok("pod deleted");
        String id = startLive(vsCode(true, null));

        bridge.callTool("c1", VsCodeToolPolicy.RUN_COMMAND, command("oc delete pod checkout-1 -n demo"));

        StepVerifier.create(useCase.events(id).skip(1))
                .expectNext(new PromptEvent.ApprovalRequested("c1", ToolRisk.ALWAYS_ASK, "It may change a cluster (oc delete)"))
                .then(() -> assertThat(bridge.remoteCalls).isEmpty())
                .then(() -> useCase.decide(id, "c1", true).block())
                .expectNext(new PromptEvent.ApprovalResolved("c1", true, "you"))
                .expectNextMatches(event -> event instanceof PromptEvent.ToolResult result && result.outcome().equals("ok"))
                .thenCancel()
                .verify(Duration.ofSeconds(5));
        assertThat(bridge.remoteCalls).hasSize(1);
    }

    @Test
    void anUnansweredApprovalCountsAsDenied() {
        bridge.tools = List.of(RUN);
        useCase.approvalTimeout = Duration.ofMillis(50);
        String id = startLive(vsCode(false, null));

        bridge.callTool("c1", VsCodeToolPolicy.RUN_COMMAND, command("ls"));

        StepVerifier.create(useCase.events(id).skip(2))
                .expectNext(new PromptEvent.ApprovalResolved("c1", false, "timeout"))
                .expectNextMatches(event -> event instanceof PromptEvent.ToolResult result
                        && result.outcome().equals(ToolOutput.DENIED) && result.output().contains("did not answer"))
                .thenCancel()
                .verify(Duration.ofSeconds(5));
        assertThat(bridge.remoteCalls).isEmpty();
    }

    @Test
    void anApprovalCanOnlyBeAnsweredOnceAndOnlyWhileItWaits() {
        bridge.tools = List.of(RUN);
        String id = startLive(vsCode(false, null));
        bridge.callTool("c1", VsCodeToolPolicy.RUN_COMMAND, command("ls"));

        assertThatThrownBy(() -> useCase.decide(id, "other-call", true).block()).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> useCase.decide("other-run", "c1", true).block()).isInstanceOf(ResponseStatusException.class);
        useCase.decide(id, "c1", false).block();
        assertThatThrownBy(() -> useCase.decide(id, "c1", true).block())
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        assertThat(bridge.remoteCalls).isEmpty();
    }

    @Test
    void cancellingARunDropsItsWaitingApprovals() {
        bridge.tools = List.of(RUN);
        String id = startLive(vsCode(false, null));
        bridge.callTool("c1", VsCodeToolPolicy.RUN_COMMAND, command("ls"));

        useCase.cancel(id).block();

        List<PromptEvent> events = useCase.events(id).collectList().block(Duration.ofSeconds(5));
        assertThat(events.get(events.size() - 1)).isEqualTo(new PromptEvent.Error("cancelled", "The request was cancelled."));
        assertThatThrownBy(() -> useCase.decide(id, "c1", true).block()).isInstanceOf(ResponseStatusException.class);
        assertThat(bridge.remoteCalls).isEmpty();
    }

    @Test
    void aToolThatWasNotOfferedIsRefusedWithoutReachingVsCode() {
        bridge.tools = List.of(RUN, READ, CREATE);
        String id = startLive(vsCode(true, null));

        bridge.callTool("c1", "jira_create_issue", Map.of("title", "x"));
        bridge.finish();

        PromptEvent.ToolResult result = single(useCase.events(id).collectList().block(Duration.ofSeconds(5)),
                PromptEvent.ToolResult.class);
        assertThat(result.outcome()).isEqualTo(ToolOutput.FAILED);
        assertThat(result.output()).contains("was not offered");
        assertThat(bridge.remoteCalls).isEmpty();
    }

    private static BridgeTool vsCodeTool(String name) {
        return new BridgeTool(name, "A tool of VS Code.", Map.of("type", "object"), "vscode", List.of());
    }

    @Test
    void vsCodesOwnToolsForEditingAndRunningAreNotOfferedBecauseTheyOnlyWorkInItsChatView() {
        bridge.tools = List.of(RUN, READ, CREATE, vsCodeTool("copilot_multiReplaceString"), vsCodeTool("copilot_createFile"),
                vsCodeTool("copilot_insertEdit"), vsCodeTool("run_in_terminal"), vsCodeTool("manage_todo_list"));
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        assertThat(useCase.toolsets().get(0).choices()).extracting("name")
                .containsExactly("get_pod_logs", "triage_run_command", "copilot_readFile", "jira_create_issue");
        assertThat(useCase.toolsets().get(2).choices()).extracting("name")
                .containsExactly("triage_run_command", "copilot_readFile", "jira_create_issue");

        // a choice kept from before, when they were still listed, is passed over
        useCase.submit(all(true, List.of("triage_run_command", "copilot_multiReplaceString", "run_in_terminal"))).block();
        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name).containsExactly("triage_run_command");
        assertThat(bridge.lastRun.prompt()).contains("edit_file or write_file");
    }

    @Test
    void aToolThatTurnsOutToNeedTheChatViewIsExplainedToTheModelAndNotOfferedAgain() {
        BridgeTool browser = vsCodeTool("copilot_openSimpleBrowser");
        bridge.tools = List.of(RUN, READ, browser);
        bridge.remoteReply = ToolOutput.failed("VS Code could not run copilot_openSimpleBrowser: Invalid input. Some of "
                + "VS Code's tools only work inside its own chat view. Use triage_run_command or another tool instead.");
        String id = startLive(all(true, null));
        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name).contains("copilot_openSimpleBrowser");

        bridge.callTool("c1", "copilot_openSimpleBrowser", Map.of("url", "http://localhost:3000"));
        bridge.finish();

        PromptEvent.ToolResult result = single(useCase.events(id).collectList().block(Duration.ofSeconds(5)),
                PromptEvent.ToolResult.class);
        assertThat(result.outcome()).isEqualTo(ToolOutput.FAILED);
        assertThat(result.output())
                .isEqualTo("copilot_openSimpleBrowser only works inside VS Code's own chat view, so it cannot be used from "
                        + "here and will not be offered again. " + BridgeUseCase.INSTEAD);
        assertThat(useCase.toolsets().get(0).choices()).extracting("name")
                .containsExactly("get_pod_logs", "triage_run_command", "copilot_readFile");
    }

    @Test
    void aToolThatFailsForAnotherReasonStaysOnOffer() {
        bridge.tools = List.of(RUN, READ, CREATE);
        // another extension's tool saying the input was wrong: the model can put that right
        bridge.remoteReply = ToolOutput.failed("VS Code could not run jira_create_issue: Invalid input. Some of VS Code's "
                + "tools only work inside its own chat view. Use triage_run_command or another tool instead.");
        String id = startLive(all(true, null));

        bridge.callTool("c1", "jira_create_issue", Map.of());
        bridge.finish();

        PromptEvent.ToolResult result = single(useCase.events(id).collectList().block(Duration.ofSeconds(5)),
                PromptEvent.ToolResult.class);
        assertThat(result.output()).startsWith("VS Code could not run jira_create_issue: Invalid input.");
        assertThat(useCase.toolsets().get(0).choices()).extracting("name").contains("jira_create_issue");
    }

    // ── every tool at once ───────────────────────────────────────────────────

    private static PromptRequest all(boolean autoRun, List<String> tools) {
        return new PromptRequest("why is checkout failing?", null, false, BridgeUseCase.ALL_TOOLSET, autoRun, tools);
    }

    @Test
    void allListsEveryToolWithTheAppsOwnFirstThenTheCommandToolThenReadOnlyOnes() {
        bridge.tools = List.of(CREATE, READ, RUN);

        Toolset all = useCase.toolsets().get(0);

        assertThat(all.id()).isEqualTo("all");
        assertThat(all.approvals()).isTrue();
        assertThat(all.choices()).extracting("name", "source", "approval", "selected").containsExactly(
                org.assertj.core.groups.Tuple.tuple("get_pod_logs", "app", ToolRisk.NONE, true),
                org.assertj.core.groups.Tuple.tuple("triage_run_command", "bridge", ToolRisk.ASK, true),
                org.assertj.core.groups.Tuple.tuple("copilot_readFile", "vscode", ToolRisk.NONE, true),
                org.assertj.core.groups.Tuple.tuple("jira_create_issue", "vscode", ToolRisk.ASK, true));
    }

    @Test
    void allStillWorksWhenVsCodeOffersNoTools() {
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));
        assertThat(useCase.toolsets().get(0).choices()).extracting("name").containsExactly("get_pod_logs");

        useCase.submit(all(false, null)).block();

        assertThat(bridge.lastRun.tools()).containsExactly(LOGS);
        assertThat(bridge.lastRun.prompt())
                .startsWith("You are working with the user through the Triage Agent app")
                .contains("get_pod_logs")
                .doesNotContain("triage_run_command")
                .endsWith("\n\nThe user's request:\nwhy is checkout failing?");
    }

    @Test
    void aPromptWithEveryToolSendsEachCallToWhereItRuns() {
        bridge.tools = List.of(RUN, READ, CREATE);
        String id = startLive(all(false, null));

        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name)
                .containsExactly("get_pod_logs", "triage_run_command", "copilot_readFile", "jira_create_issue");
        assertThat(bridge.lastRun.maxToolRounds()).isEqualTo(BridgeUseCase.VSCODE_TOOL_ROUNDS);
        assertThat(bridge.lastRun.prompt())
                .contains("Every tool listed with this request is available")
                .contains("Shell commands and VS Code's own tools:")
                .contains("DENIED")
                .endsWith("The user's request:\nwhy is checkout failing?");

        // the app's own tool runs here, without asking and without reaching VS Code
        bridge.callTool("c1", "get_pod_logs", Map.of());
        assertThat(bridge.remoteCalls).isEmpty();
        // a read-only tool of VS Code's runs there, without asking
        bridge.callTool("c2", "copilot_readFile", Map.of("filePath", "pom.xml"));
        assertThat(bridge.remoteCalls).containsExactly("copilot_readFile");
        // a command waits for the person
        bridge.callTool("c3", VsCodeToolPolicy.RUN_COMMAND, command("git status"));
        assertThat(bridge.remoteCalls).containsExactly("copilot_readFile");
        useCase.decide(id, "c3", true).block();
        bridge.finish();

        List<PromptEvent> events = useCase.events(id).collectList().block(Duration.ofSeconds(5));
        assertThat(bridge.remoteCalls).containsExactly("copilot_readFile", VsCodeToolPolicy.RUN_COMMAND);
        assertThat(events.stream().filter(PromptEvent.ApprovalRequested.class::isInstance)).hasSize(1);
        assertThat(events.stream().filter(PromptEvent.ToolResult.class::isInstance).map(PromptEvent.ToolResult.class::cast))
                .extracting(PromptEvent.ToolResult::output).containsExactly("log line", "remote output", "remote output");
    }

    @Test
    void theRunOcHintIsOnlyGivenWhenRunOcIsOffered() {
        bridge.tools = List.of(RUN);
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        useCase.submit(all(false, null)).block();
        assertThat(bridge.lastRun.prompt()).doesNotContain("use run_oc rather than");

        BridgeUseCase withOc = new BridgeUseCase(List.of(bridge), bridge, List.of(named("oc", "run_oc", true)), () -> workFolder, clock);
        withOc.submit(all(false, null)).block();
        assertThat(bridge.lastRun.prompt()).contains("use run_oc rather than a shell command");
    }

    @Test
    void aToolbeltThatOptsOutIsNotPartOfAll() {
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));
        BridgeUseCase mixed = new BridgeUseCase(List.of(bridge), bridge, List.of(named("oc", "run_oc", true), named("sample", "get_pod_logs", false)),
                () -> workFolder, clock);

        assertThat(mixed.toolsets()).extracting(Toolset::id).containsExactly("all", "oc", "sample");
        assertThat(mixed.toolsets().get(0).choices()).extracting("name").containsExactly("run_oc");
        mixed.submit(all(false, null)).block();
        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name).containsExactly("run_oc");
        // it can still be asked for by its own id
        mixed.submit(new PromptRequest("p", null, false, "sample")).block();
        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name).containsExactly("get_pod_logs");
    }

    @Test
    void thePersonCanSwitchToolsOffButNotAllOfThem() {
        bridge.tools = List.of(RUN, READ, CREATE);
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        useCase.submit(all(false, List.of("copilot_readFile", "get_pod_logs", "not_registered"))).block();

        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name).containsExactly("get_pod_logs", "copilot_readFile");
        assertThat(bridge.lastExecutor.execute("c1", VsCodeToolPolicy.RUN_COMMAND, command("ls"), bridge.context("c1")).block().outcome())
                .isEqualTo(ToolOutput.FAILED);
        assertThat(bridge.remoteCalls).isEmpty();
        assertThatThrownBy(() -> useCase.submit(all(false, List.of())).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least one");
    }

    @Test
    void allKeepsToTheMostAModelAccepts() {
        List<BridgeTool> many = new ArrayList<>(List.of(RUN));
        for (int i = 0; i < VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT + 10; i++) {
            many.add(new BridgeTool("tool_" + i, "", Map.of(), "vscode", List.of()));
        }
        many.add(READ);
        bridge.tools = many;
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        useCase.submit(all(false, null)).block();

        // what is left out is the tail of the least useful group, never the app's tools or the read-only ones
        assertThat(bridge.lastRun.tools()).hasSize(VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT);
        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name)
                .startsWith("get_pod_logs", "triage_run_command", "copilot_readFile", "tool_0");
        List<?> selected = useCase.toolsets().get(0).choices().stream().filter(choice -> choice.selected()).toList();
        assertThat(selected).hasSize(VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT);
        assertThatThrownBy(() -> useCase.submit(all(false, many.stream().map(BridgeTool::name).toList())).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at most");
    }

    @Test
    void anAppToolKeepsItsNameWhenVsCodeHasOneCalledTheSame() {
        bridge.tools = List.of(RUN, new BridgeTool("get_pod_logs", "Someone else's.", Map.of(), "vscode", List.of()));
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));

        useCase.submit(all(false, null)).block();

        assertThat(bridge.lastRun.tools()).extracting(ToolDefinition::name).containsExactly("get_pod_logs", "triage_run_command");
        assertThat(bridge.lastExecutor.execute("c1", "get_pod_logs", Map.of(), bridge.context("c1")).block())
                .isEqualTo(ToolOutput.ok("log line"));
        assertThat(bridge.remoteCalls).isEmpty();
    }

    @Test
    void aCommandStartsInTheWorkFolderUnlessItNamesAnother() {
        workFolder = "/Users/me/triage-workspace";
        bridge.tools = List.of(RUN, READ);
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));
        useCase.submit(all(true, null)).block();

        assertThat(bridge.lastRun.tools().get(1).description()).contains("It runs in /Users/me/triage-workspace,");
        assertThat(bridge.lastRun.tools().get(1).inputSchema()).isEqualTo(RUN.inputSchema());

        run(Map.of("command", "ls"));
        run(Map.of("command", "git log", "cwd", "checkout"));
        run(Map.of("command", "git log", "cwd", "checkout/src/../docs"));
        run(Map.of("command", "ls", "cwd", "/tmp"));
        run(Map.of("command", "ls", "cwd", "~/Downloads"));
        run(Map.of("command", "ls", "cwd", "  "));
        bridge.lastExecutor.execute("c7", "copilot_readFile", Map.of("filePath", "a"), bridge.context("c7")).block();

        assertThat(bridge.remoteInputs).extracting(input -> input.get("cwd")).containsExactly(
                "/Users/me/triage-workspace",
                "/Users/me/triage-workspace/checkout",
                "/Users/me/triage-workspace/checkout/docs",
                "/tmp",
                "~/Downloads",
                "/Users/me/triage-workspace",
                null);
        assertThat(bridge.remoteInputs.get(1)).containsEntry("command", "git log");
    }

    @Test
    void withoutAWorkFolderACommandIsSentAsItIs() {
        bridge.tools = List.of(RUN);
        bridge.reply = Flux.just(new PromptEvent.Done("m", 0, null));
        useCase.submit(vsCode(true, null)).block();

        run(Map.of("command", "ls"));

        assertThat(bridge.lastRun.tools().get(0).description()).isEqualTo("Runs a shell command.");
        assertThat(bridge.remoteInputs).containsExactly(Map.of("command", "ls"));
    }

    private void run(Map<String, Object> input) {
        bridge.lastExecutor.execute("c", VsCodeToolPolicy.RUN_COMMAND, input, bridge.context("c")).block();
    }

    private static ToolbeltPort named(String id, String tool, boolean inAll) {
        return new ToolbeltPort() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String label() {
                return id;
            }

            @Override
            public String description() {
                return id;
            }

            @Override
            public List<ToolDefinition> tools() {
                return List.of(new ToolDefinition(tool, tool, Map.of("type", "object")));
            }

            @Override
            public boolean inAll() {
                return inAll;
            }

            @Override
            public Mono<ToolOutput> call(String name, Map<String, Object> input) {
                return Mono.just(ToolOutput.ok(id + " output"));
            }
        };
    }

    private String startLive(PromptRequest request) {
        bridge.goLive();
        return useCase.submit(request).block().id();
    }

    private static <T> T single(List<PromptEvent> events, Class<T> type) {
        List<T> matching = events.stream().filter(type::isInstance).map(type::cast).toList();
        assertThat(matching).hasSize(1);
        return matching.get(0);
    }

    /** Records what the use case asked for and plays back a scripted reply. */
    private static final class StubBridge implements AgentPort, BridgePort {
        boolean connected = true;
        /** Why Claude cannot take a prompt, or null when it can. */
        String claudeProblem;
        int refreshes;
        boolean cancelled;
        Flux<PromptEvent> reply = Flux.empty();
        List<BridgeTool> tools = List.of();
        ToolOutput remoteReply = ToolOutput.ok("remote output");
        final List<String> remoteCalls = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> remoteInputs = new CopyOnWriteArrayList<>();
        AgentRun lastRun;
        ToolExecutor lastExecutor;
        private Sinks.Many<PromptEvent> live;

        @Override
        public BridgeStatus status() {
            return connected
                    ? new BridgeStatus(true, 1, Instant.EPOCH, false, Map.of(), List.of(), "token")
                    : BridgeStatus.offline("token");
        }

        @Override
        public List<AgentInfo> agents() {
            if (!connected) {
                return List.of(AgentInfo.unavailable("copilot", "Copilot", "Triage Bridge is not connected."),
                        AgentInfo.unavailable("claude", "Claude", "Triage Bridge is not connected."));
            }
            return List.of(
                    new AgentInfo("copilot", "Copilot", true, null,
                            List.of(new ModelInfo("gpt", "GPT", "copilot", "gpt", "1", 64_000)), Map.of()),
                    new AgentInfo("claude", "Claude", claudeProblem == null, claudeProblem, List.of(), Map.of()));
        }

        @Override
        public void refreshAgents() {
            refreshes++;
        }

        @Override
        public List<BridgeTool> tools() {
            return tools;
        }

        @Override
        public Flux<PromptEvent> run(AgentRun run, ToolExecutor toolExecutor) {
            lastRun = run;
            lastExecutor = toolExecutor;
            return reply.doOnCancel(() -> cancelled = true);
        }

        /** Like the real adapter: events arrive one by one, and tool calls go through the executor. */
        void goLive() {
            live = Sinks.many().unicast().onBackpressureBuffer();
            reply = live.asFlux();
        }

        ToolContext context(String callId) {
            return new ToolContext() {
                @Override
                public void emit(PromptEvent event) {
                    if (live != null) {
                        live.tryEmitNext(event);
                    }
                }

                @Override
                public Mono<ToolOutput> invokeRemote(String name, Map<String, Object> input) {
                    return Mono.fromSupplier(() -> {
                        remoteCalls.add(name);
                        remoteInputs.add(input);
                        return remoteReply;
                    });
                }
            };
        }

        void callTool(String callId, String name, Map<String, Object> input) {
            live.tryEmitNext(new PromptEvent.ToolCall(callId, name, input));
            lastExecutor.execute(callId, name, input, context(callId)).subscribe(
                    output -> live.tryEmitNext(new PromptEvent.ToolResult(callId, name, output.content(), output.outcome())));
        }

        void finish() {
            live.tryEmitNext(new PromptEvent.Done("m", 1, null));
            live.tryEmitComplete();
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
