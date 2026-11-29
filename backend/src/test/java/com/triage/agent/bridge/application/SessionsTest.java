package com.triage.agent.bridge.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.bridge.adapters.outbound.SessionToolbeltAdapter;
import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.BridgeTool;
import com.triage.agent.bridge.domain.Message;
import com.triage.agent.bridge.domain.ModelInfo;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.SavedSession;
import com.triage.agent.bridge.domain.SavedTurn;
import com.triage.agent.bridge.domain.SessionDetail;
import com.triage.agent.bridge.domain.SessionSummary;
import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.Transcript;
import com.triage.agent.bridge.ports.outbound.AgentPort;
import com.triage.agent.bridge.ports.outbound.BridgePort;
import com.triage.agent.bridge.ports.outbound.ImageStorePort;
import com.triage.agent.bridge.ports.outbound.ScopePort;
import com.triage.agent.bridge.ports.outbound.SelectionPort;
import com.triage.agent.bridge.ports.outbound.SessionStorePort;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

/**
 * What makes a prompt part of a session: follow-ups that carry what was said, a model that is
 * pushed on when it stops in the middle, questions to the person, and the findings report.
 */
class SessionsTest {

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final String ALL = BridgeUseCase.ALL_TOOLSET;
    private static final Map<String, Object> REPORT = Map.of(
            "summary", "Checkout cannot reach pricing.",
            "rootCause", "The pricing URL points at a service that does not exist.",
            "locations", List.of(Map.of("file", "checkout/src/main/resources/application.yml", "line", 14)),
            "confidence", 80);

    private ScriptedAgent agent;
    private List<ToolbeltPort> toolbelts;
    private BridgeUseCase useCase;
    private String logOutput = "ERROR Connection refused: pricing-service:8080";

    @BeforeEach
    void setUp() {
        agent = new ScriptedAgent();
        ToolbeltPort logs = new ToolbeltPort() {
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
                return List.of(new ToolDefinition("get_pod_logs", "logs", Map.of("type", "object")));
            }

            @Override
            public Mono<String> instructions() {
                return Mono.just("Read the logs first.");
            }

            @Override
            public Mono<ToolOutput> call(String name, Map<String, Object> input) {
                return Mono.fromSupplier(() -> ToolOutput.ok(logOutput));
            }
        };
        toolbelts = List.of(new SessionToolbeltAdapter(), logs);
        useCase = new BridgeUseCase(List.of(agent), agent, toolbelts,
                List.of(picks(SelectionPort.REPOS), picks(SelectionPort.CLUSTERS), picks(SelectionPort.SKILLS)),
                () -> null, new TickingClock());
    }

    /** Describes each pick as "kind: id". A pick named "missing" does not exist; one named "broken" cannot be read. */
    private static SelectionPort picks(String kind) {
        return new SelectionPort() {
            @Override
            public String kind() {
                return kind;
            }

            @Override
            public Mono<String> describe(List<String> picks) {
                return Mono.fromSupplier(() -> {
                    if (picks.contains("missing")) {
                        throw new IllegalArgumentException("There is nothing named missing among the " + kind + ".");
                    }
                    if (picks.contains("broken")) {
                        throw new IllegalStateException("disk on fire");
                    }
                    return kind + ": " + String.join(", ", picks);
                });
            }
        };
    }

    // ── a session carries on ─────────────────────────────────────────────────

    @Test
    void aFollowUpIsSentWithEverythingSaidSoFar() {
        agent.reply(run -> Flux.concat(
                Flux.just(new PromptEvent.Chunk("Looking. ")),
                run.call("c1", "get_pod_logs", Map.of("pod", "checkout")),
                Flux.just(new PromptEvent.Chunk("Pricing refuses connections, and nothing listens on that port in "
                        + "this namespace, which is why every call from checkout fails after the timeout of thirty "
                        + "seconds that the client sets for itself."), done())));
        PromptAccepted first = submit(all("why is checkout failing?"));
        events(first);

        agent.reply(run -> Flux.just(new PromptEvent.Chunk("Since Tuesday."), done()));
        PromptAccepted second = submit(all("since when?").in(first.conversation()));
        events(second);

        assertThat(second.conversation()).isEqualTo(first.conversation());
        assertThat(second.id()).isNotEqualTo(first.id());
        AgentRun followUp = agent.runs.get(1);
        // only what is new is the prompt; the guidance stays with the first message, as it was sent
        assertThat(followUp.prompt()).isEqualTo("since when?");
        assertThat(followUp.session()).isNull();
        assertThat(followUp.history()).hasSize(4);
        assertThat(followUp.history().get(0).text()).isEqualTo(agent.runs.get(0).prompt())
                .contains("Read the logs first.").endsWith("The user's request:\nwhy is checkout failing?");
        assertThat(followUp.history().get(1)).isEqualTo(Message.assistant("Looking. ",
                List.of(new Message.Call("c1", "get_pod_logs", Map.of("pod", "checkout")))));
        assertThat(followUp.history().get(2).results()).singleElement()
                .isEqualTo(new Message.Result("c1", "get_pod_logs", logOutput));
        assertThat(followUp.history().get(3).text()).startsWith("Pricing refuses connections");

        // and the third message sees the second
        agent.reply(run -> Flux.just(done()));
        events(submit(all("thanks").in(first.conversation())));
        assertThat(agent.runs.get(2).history()).extracting(Message::text)
                .contains("since when?", "Since Tuesday.");
    }

    @Test
    void anAgentThatKeepsTheConversationItselfIsOnlySentWhatIsNew() {
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("It is the pricing URL."), done("claude-1")));
        PromptAccepted first = submit(all("why is checkout failing?").withAgent("claude"));
        assertThat(last(events(first), PromptEvent.Done.class).session()).isEqualTo("claude-1");

        agent.reply(run -> Flux.just(new PromptEvent.Chunk("Line 14."), done("claude-1")));
        events(submit(all("which line?").withAgent("claude").in(first.conversation())));

        AgentRun followUp = agent.runs.get(1);
        assertThat(followUp.session()).isEqualTo("claude-1");
        assertThat(followUp.prompt()).isEqualTo("which line?");
        assertThat(followUp.history()).isEmpty();
    }

    @Test
    void anAgentThatTakesOneTextIsSentTheSessionWrittenOut() {
        // Claude answered the first message without leaving a conversation to go back to
        agent.reply(run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()),
                Flux.just(new PromptEvent.Chunk("It is the pricing URL, which names a service that was renamed last "
                        + "week; the old name no longer resolves, so the connection is refused straight away and "
                        + "checkout gives up."), done())));
        PromptAccepted first = submit(all("why is checkout failing?").withAgent("claude"));
        events(first);

        agent.reply(run -> Flux.just(done()));
        events(submit(all("which line?").withAgent("claude").in(first.conversation())));

        AgentRun followUp = agent.runs.get(1);
        assertThat(followUp.history()).isEmpty();
        assertThat(followUp.session()).isNull();
        assertThat(followUp.prompt())
                .startsWith("You are working with the user")
                .contains(BridgeUseCase.EARLIER_HEADER)
                .contains("[The user said]\nwhy is checkout failing?")
                .contains("[You called the tool get_pod_logs with {}. It returned]\n" + logOutput)
                .contains("[You said]\nIt is the pricing URL")
                .endsWith("The user's request:\nwhich line?");
    }

    @Test
    void theSessionMovesWithThePersonWhenTheyChangeAgent() {
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("From Claude."), done("claude-1")));
        PromptAccepted first = submit(all("one").withAgent("claude"));
        events(first);
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("From Copilot."), done()));
        events(submit(all("two").withAgent("copilot").in(first.conversation())));
        agent.reply(run -> Flux.just(done("claude-2")));
        events(submit(all("three").withAgent("claude").in(first.conversation())));

        // Copilot is given what Claude said, as history
        assertThat(agent.runs.get(1).history()).extracting(Message::text).contains("From Claude.");
        // Claude's own conversation has not seen Copilot's turn, so it is not resumed
        assertThat(agent.runs.get(2).session()).isNull();
        assertThat(agent.runs.get(2).prompt()).contains("From Copilot.").endsWith("The user's request:\nthree");
    }

    @Test
    void anAgentThatFailedInBetweenStillBreaksTheFirstOnesOwnConversation() {
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("From Claude."), done("claude-1")));
        PromptAccepted first = submit(all("one").withAgent("claude"));
        events(first);
        agent.reply(run -> Flux.just(new PromptEvent.Error("failed", "Copilot is not signed in.")));
        events(submit(all("two").withAgent("copilot").in(first.conversation())));
        agent.reply(run -> Flux.just(done("claude-2")));
        events(submit(all("three").withAgent("claude").in(first.conversation())));

        // Claude's own conversation never saw "two", so the session is written out for it
        AgentRun back = agent.runs.get(2);
        assertThat(back.session()).isNull();
        assertThat(back.prompt()).contains("From Claude.").endsWith("The user's request:\ntwo\n\nthree");
    }

    @Test
    void aConversationTheAgentLostIsSentAgainWrittenOut() {
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("It is the pricing URL."), done("claude-1")));
        PromptAccepted first = submit(all("why is checkout failing?").withAgent("claude"));
        events(first);

        agent.reply(run -> Flux.just(new PromptEvent.Error(BridgeUseCase.SESSION_GONE, "No conversation found.")));
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("Line 14."), done("claude-2")));
        PromptAccepted second = submit(all("which line?").withAgent("claude").in(first.conversation()));

        assertThat(events(second)).containsExactly(new PromptEvent.Chunk("Line 14."),
                new PromptEvent.Done("m", 0, 1500L, "claude-2"));
        assertThat(agent.runs.get(1).session()).isEqualTo("claude-1");
        AgentRun again = agent.runs.get(2);
        assertThat(again.session()).isNull();
        assertThat(again.prompt()).contains("[You said]\nIt is the pricing URL.").endsWith("The user's request:\nwhich line?");
        // what was said twice is in the session once
        assertThat(count(again.prompt(), "which line?")).isEqualTo(1);

        agent.reply(run -> Flux.just(done("claude-2")));
        events(submit(all("thanks").withAgent("claude").in(first.conversation())));
        assertThat(agent.runs.get(3).session()).isEqualTo("claude-2");
    }

    @Test
    void aSessionThatIsGoneIsNotFoundAndOneThatIsAnsweringIsBusy() {
        assertThatThrownBy(() -> submit(all("hello").in("no-such-session")))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(e.getReason()).contains("no longer kept");
                });

        agent.reply(run -> Flux.concat(Flux.just(new PromptEvent.Chunk("thinking")), Flux.never()));
        PromptAccepted first = submit(all("why is checkout failing?"));
        assertThatThrownBy(() -> submit(all("hurry up").in(first.conversation())))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        // once it is stopped the session can go on, and the model is told what it had said
        useCase.cancel(first.id()).block();
        assertThat(last(events(first), PromptEvent.Error.class).code()).isEqualTo("cancelled");
        agent.reply(run -> Flux.just(done()));
        events(submit(all("try again").in(first.conversation())));
        assertThat(agent.runs.get(1).history()).extracting(Message::text).contains("thinking");
        assertThat(agent.runs.get(1).prompt()).isEqualTo("try again");
    }

    @Test
    void aMessageThatWentUnansweredIsSentAlongWithTheNextOne() {
        agent.reply(run -> Flux.just(new PromptEvent.Error("blocked", "Copilot blocked this request.")));
        PromptAccepted first = submit(all("why is checkout failing?"));
        assertThat(last(events(first), PromptEvent.Error.class).code()).isEqualTo("blocked");

        agent.reply(run -> Flux.just(done()));
        events(submit(all("again, please").in(first.conversation())));

        // models expect turns, so the two messages in a row reach it as one
        assertThat(agent.runs.get(1).history()).isEmpty();
        assertThat(agent.runs.get(1).prompt()).endsWith("The user's request:\nwhy is checkout failing?\n\nagain, please");
    }

    @Test
    void aCallThatWasStoppedHalfwayStillHasAnAnswerInTheHistory() {
        Sinks.Many<PromptEvent> live = Sinks.many().unicast().onBackpressureBuffer();
        agent.reply(run -> live.asFlux());
        PromptAccepted first = submit(all("why is checkout failing?"));
        live.tryEmitNext(new PromptEvent.ToolCall("c1", "get_pod_logs", Map.of()));
        useCase.cancel(first.id()).block();
        events(first);

        agent.reply(run -> Flux.just(done()));
        events(submit(all("go on").in(first.conversation())));

        assertThat(agent.runs.get(1).history().get(2).results()).singleElement()
                .isEqualTo(new Message.Result("c1", "get_pod_logs", Transcript.NOT_RUN));
    }

    @Test
    void aLongSessionIsCutDownToWhatTheModelCanRead() {
        logOutput = "x".repeat(25_000);
        PromptAccepted first = null;
        for (int i = 0; i < 6; i++) {
            int round = i;
            agent.reply(run -> Flux.concat(run.call("c" + round, "get_pod_logs", Map.of()),
                    Flux.just(new PromptEvent.Chunk("Nothing unusual in this part of the log, which only shows the "
                            + "service starting up, registering its routes and answering the health check that the "
                            + "platform sends every ten seconds."), done())));
            PromptRequest request = all("look at part " + i);
            first = first == null ? submit(request) : submit(request.in(first.conversation()));
            events(i == 0 ? first : new PromptAccepted(agent.runs.get(i).id(), first.conversation()));
        }

        // the stand-in's model reads 64,000 tokens, so half of that in characters is the budget
        List<Message> history = agent.runs.get(5).history();
        assertThat(Transcript.size(history)).isLessThanOrEqualTo(96_000);
        assertThat(history.get(0).text()).endsWith("look at part 0");
        assertThat(history.stream().filter(Message::fromUser)).hasSize(5);
        // the newest output is whole, the oldest is not
        assertThat(history.get(history.size() - 2).results().get(0).content()).hasSize(25_000);
        assertThat(history.get(2).results().get(0).content().length()).isLessThan(2_000);
    }

    // ── a model that stops in the middle ─────────────────────────────────────

    @Test
    void aModelThatStopsAfterLookingIsToldToCarryOnAndItsReportIsShown() {
        agent.reply(run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()),
                Flux.just(new PromptEvent.Chunk("The log shows refused connections."), done())));
        agent.reply(run -> Flux.concat(run.call("c2", "report_findings", REPORT),
                Flux.just(new PromptEvent.Chunk("Fix the URL and redeploy."), done())));

        PromptAccepted accepted = submit(all("why is checkout failing?"));
        List<PromptEvent> events = events(accepted);

        assertThat(events).extracting(event -> event.getClass().getSimpleName()).containsExactly(
                "ToolCall", "ToolResult", "Chunk", "Nudged", "ToolCall", "Reported", "ToolResult", "Chunk", "Done");
        assertThat(events.get(3)).isEqualTo(new PromptEvent.Nudged(PromptEvent.Nudged.STOPPED_EARLY));
        PromptEvent.Reported reported = (PromptEvent.Reported) events.get(5);
        assertThat(reported.callId()).isEqualTo("c2");
        assertThat(reported.findings().rootCause()).contains("does not exist");
        assertThat(reported.findings().locations().get(0).line()).isEqualTo(14);
        // one answer for the person: both runs counted, timed from the start
        assertThat(events.get(8)).isEqualTo(new PromptEvent.Done("m", 2, 1500L));

        assertThat(agent.runs).hasSize(2);
        AgentRun nudge = agent.runs.get(1);
        assertThat(nudge.id()).isEqualTo(accepted.id() + "-1");
        assertThat(nudge.prompt()).isEqualTo(BridgeUseCase.NUDGE_TEXT);
        assertThat(nudge.history()).extracting(Message::text).contains("The log shows refused connections.");
        assertThat(nudge.tools()).isEqualTo(agent.runs.get(0).tools());
    }

    @Test
    void aReplyOfDoneToTheNudgeIsNeverShownAndLeavesNoTrace() {
        agent.reply(run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()),
                Flux.just(new PromptEvent.Chunk("One pod, and it is healthy."), done())));
        agent.reply(run -> Flux.just(new PromptEvent.Chunk(" DO"), new PromptEvent.Chunk("NE.\n"), done()));

        PromptAccepted accepted = submit(all("how many pods are there?"));
        List<PromptEvent> events = events(accepted);

        assertThat(events).extracting(event -> event.getClass().getSimpleName())
                .containsExactly("ToolCall", "ToolResult", "Chunk", "Done");
        assertThat(agent.runs).hasSize(2);

        agent.reply(run -> Flux.just(done()));
        events(submit(all("thanks").in(accepted.conversation())));
        assertThat(agent.runs.get(2).history()).extracting(Message::text)
                .contains("One pod, and it is healthy.")
                .doesNotContain(BridgeUseCase.NUDGE_TEXT)
                .noneMatch(text -> text.contains("DONE"));
    }

    @Test
    void aReplyThatOnlyStartsLikeDoneIsShownInFull() {
        agent.reply(run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()), Flux.just(done())));
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("Do"), new PromptEvent.Chunk("cker is not involved; the "
                + "service itself refuses."), done()));

        List<PromptEvent> events = events(submit(all("why is checkout failing?")));

        assertThat(events.subList(2, events.size())).containsExactly(
                new PromptEvent.Nudged(PromptEvent.Nudged.STOPPED_EARLY),
                new PromptEvent.Chunk("Docker is not involved; the service itself refuses."),
                new PromptEvent.Done("m", 2, 1500L));
    }

    @Test
    void aModelThatStallsAgainIsToldToFinishAndThenLeftAlone() {
        agent.reply(run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()), Flux.just(done())));
        agent.reply(run -> Flux.concat(run.call("c2", "get_pod_logs", Map.of()),
                Flux.just(new PromptEvent.Chunk("Now I will read the configuration."), done())));
        agent.reply(run -> Flux.concat(run.call("c3", "get_pod_logs", Map.of()),
                Flux.just(new PromptEvent.Chunk("Still looking."), done())));

        List<PromptEvent> events = events(submit(all("why is checkout failing?")));

        assertThat(agent.runs).hasSize(3);
        assertThat(agent.runs.get(1).prompt()).isEqualTo(BridgeUseCase.NUDGE_TEXT);
        assertThat(agent.runs.get(2).prompt()).isEqualTo(BridgeUseCase.FINISH_TEXT);
        assertThat(events.stream().filter(PromptEvent.Nudged.class::isInstance)).containsExactly(
                new PromptEvent.Nudged(PromptEvent.Nudged.STOPPED_EARLY), new PromptEvent.Nudged(PromptEvent.Nudged.NO_REPORT));
        assertThat(last(events, PromptEvent.Done.class).toolRounds()).isEqualTo(3);
    }

    @Test
    void aModelThatAnswersTheNudgeInWordsIsNotPushedAgain() {
        agent.reply(run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()), Flux.just(done())));
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("There is one pod and it is healthy."), done()));

        List<PromptEvent> events = events(submit(all("how many pods are there?")));

        assertThat(agent.runs).hasSize(2);
        assertThat(events).contains(new PromptEvent.Chunk("There is one pod and it is healthy."));
    }

    @Test
    void thePlanTheModelSendsIsShownEachTimeItChangesAndABadOneIsSentBack() {
        Map<String, Object> first = Map.of("steps", List.of(
                Map.of("step", "Read the log", "status", "in_progress"), Map.of("step", "Report", "status", "pending")));
        Map<String, Object> second = Map.of("steps", List.of(
                Map.of("step", "Read the log", "status", "done"), Map.of("step", "Report", "status", "done")));
        agent.reply(run -> Flux.concat(
                run.call("p1", SessionToolbeltAdapter.UPDATE_PLAN, first),
                run.call("c1", "get_pod_logs", Map.of()),
                run.call("p2", SessionToolbeltAdapter.UPDATE_PLAN, Map.of("steps", List.of())),
                run.call("p3", SessionToolbeltAdapter.UPDATE_PLAN, second),
                run.call("c2", "report_findings", REPORT), Flux.just(done())));

        List<PromptEvent> events = events(submit(all("why is checkout failing?")));

        // each plan takes the place of the one before it on the page
        assertThat(events.stream().filter(PromptEvent.Planned.class::isInstance).map(PromptEvent.Planned.class::cast)
                .map(planned -> planned.callId() + ":" + planned.plan().settled() + "/" + planned.plan().steps().size()))
                .containsExactly("p1:0/2", "p3:2/2");
        // the model is told to carry on, not to wait for the person
        assertThat(result(events, "p1").output()).isEqualTo(SessionToolbeltAdapter.PLANNED_TEXT);
        assertThat(result(events, "p1").outcome()).isEqualTo("ok");
        // a plan with nothing in it is not shown, and the model is told what is missing
        assertThat(result(events, "p2").outcome()).isEqualTo("failed");
        assertThat(result(events, "p2").output()).contains("update_plan needs steps");
        // a plan is not a conclusion: the run still ends with its report, in one go
        assertThat(agent.runs).hasSize(1);
        assertThat(events).hasAtLeastOneElementOfType(PromptEvent.Reported.class);
    }

    @Test
    void aReplyThatOnlySaysWhatComesNextIsPushedOnEvenWithoutAToolCall() {
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("I'll check the pods in the checkout namespace."), done()));
        agent.reply(run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()),
                run.call("c2", "report_findings", REPORT), Flux.just(done())));

        List<PromptEvent> events = events(submit(all("why is checkout failing?")));

        assertThat(agent.runs).hasSize(2);
        assertThat(events).contains(new PromptEvent.Nudged(PromptEvent.Nudged.STOPPED_EARLY));
    }

    @Test
    void anAnswerIsLeftAsItIs() {
        // a plain reply that used no tools
        assertRuns(1, all("hello"), run -> Flux.just(
                new PromptEvent.Chunk("Hello! Let me know what you would like me to look into."), done()));
        // a full written answer after looking, even one that offers more
        assertRuns(1, all("why is checkout failing?"), run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()),
                Flux.just(new PromptEvent.Chunk("The cause is the pricing URL. ".repeat(60) + "I'll open a pull request if you want."),
                        done())));
        // a report
        assertRuns(1, all("why is checkout failing?"), run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()),
                run.call("c2", "report_findings", REPORT), Flux.just(done())));
        // the JSON answer has its own contract
        assertRuns(1, new PromptRequest("why?", null, true, ALL), run -> Flux.concat(
                run.call("c1", "get_pod_logs", Map.of()), Flux.just(new PromptEvent.Chunk("{}"), done())));
        // without the report tool there is nothing to push towards
        assertRuns(1, new PromptRequest("why?", null, false, "sample"), run -> Flux.concat(
                run.call("c1", "get_pod_logs", Map.of()), Flux.just(done())));
        assertRuns(1, new PromptRequest("why?", null, false, ALL, false, List.of("get_pod_logs")), run -> Flux.concat(
                run.call("c1", "get_pod_logs", Map.of()), Flux.just(done())));
        // and the same reply with it on offer is pushed on
        assertRuns(2, all("why?"), run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()), Flux.just(done())));
    }

    @Test
    void aReportThatLeavesOutTheCauseIsSentBackAndNotShown() {
        agent.reply(run -> Flux.concat(run.call("c1", "report_findings", Map.of("summary", "Something is wrong.")),
                Flux.just(done())));

        List<PromptEvent> events = events(submit(all("why is checkout failing?")));

        assertThat(events.stream().filter(PromptEvent.Reported.class::isInstance)).isEmpty();
        PromptEvent.ToolResult result = last(events, PromptEvent.ToolResult.class);
        assertThat(result.outcome()).isEqualTo(ToolOutput.FAILED);
        assertThat(result.output()).contains("report_findings again");
        // so the prompt is still without a conclusion
        assertThat(agent.runs).hasSize(2);
    }

    // ── questions to the person ──────────────────────────────────────────────

    @Test
    void aQuestionWaitsForThePersonAndTheirAnswerGoesBackToTheModel() {
        Sinks.Many<PromptEvent> live = Sinks.many().unicast().onBackpressureBuffer();
        agent.reply(run -> Flux.concat(
                run.call("q1", "ask_user", Map.of("question", "Which environment is it?", "options",
                        List.of("dev", "prod", "prod", " "), "why", "The logs differ.")),
                live.asFlux()));
        PromptAccepted accepted = submit(all("why is checkout failing?"));
        List<PromptEvent> seen = new CopyOnWriteArrayList<>();
        useCase.events(accepted.id()).subscribe(seen::add);

        assertThat(seen).containsExactly(
                new PromptEvent.ToolCall("q1", "ask_user", Map.of("question", "Which environment is it?", "options",
                        List.of("dev", "prod", "prod", " "), "why", "The logs differ.")),
                new PromptEvent.Question("q1", "Which environment is it?", List.of("dev", "prod"), "The logs differ."));

        assertThatThrownBy(() -> useCase.answer(accepted.id(), "q1", "  ").block()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.answer(accepted.id(), "other", "prod").block())
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        useCase.answer(accepted.id(), "q1", " prod \n").block();

        assertThat(seen.subList(2, seen.size())).containsExactly(
                new PromptEvent.Answered("q1", "prod", PromptEvent.Answered.BY_PERSON),
                new PromptEvent.ToolResult("q1", "ask_user", "The user answered: prod", ToolOutput.OK));
        // answered once
        assertThatThrownBy(() -> useCase.answer(accepted.id(), "q1", "dev").block()).isInstanceOf(ResponseStatusException.class);

        live.tryEmitNext(new PromptEvent.Chunk("In prod the URL is wrong. ".repeat(80)));
        live.tryEmitNext(done());
        live.tryEmitComplete();
        assertThat(last(events(accepted), PromptEvent.Done.class)).isNotNull();
    }

    @Test
    void aQuestionNobodyAnswersTellsTheModelToGoOnWithAnAssumption() {
        useCase.approvalTimeout = Duration.ofMillis(40);
        agent.reply(run -> Flux.concat(run.call("q1", "ask_user", Map.of("question", "Which environment?")),
                run.call("c2", "report_findings", REPORT), Flux.just(done())));

        List<PromptEvent> events = events(submit(all("why is checkout failing?")));

        assertThat(events).contains(new PromptEvent.Answered("q1", null, PromptEvent.Answered.BY_TIMEOUT),
                new PromptEvent.ToolResult("q1", "ask_user", BridgeUseCase.NO_ANSWER_TEXT, ToolOutput.FAILED));
    }

    @Test
    void aQuestionWithoutWordsIsSentBackAndStoppingAPromptDropsItsQuestion() {
        agent.reply(run -> Flux.concat(run.call("q1", "ask_user", Map.of("why", "curious")),
                run.call("q2", "ask_user", Map.of("question", "Which environment?")), Flux.never()));
        PromptAccepted accepted = submit(all("why is checkout failing?"));
        List<PromptEvent> seen = new CopyOnWriteArrayList<>();
        useCase.events(accepted.id()).subscribe(seen::add);

        assertThat(seen).contains(new PromptEvent.ToolResult("q1", "ask_user", BridgeUseCase.NO_QUESTION_TEXT, ToolOutput.FAILED));
        assertThat(seen.stream().filter(PromptEvent.Question.class::isInstance)).hasSize(1);

        useCase.cancel(accepted.id()).block();
        assertThatThrownBy(() -> useCase.answer(accepted.id(), "q2", "prod").block())
                .isInstanceOf(ResponseStatusException.class);
    }

    // ── what a tool hands back ───────────────────────────────────────────────

    @Test
    void aVeryLongOutputKeepsItsStartAndItsEnd() {
        logOutput = "start " + "x".repeat(50_000) + " end";
        agent.reply(run -> Flux.concat(run.call("c1", "get_pod_logs", Map.of()),
                run.call("c2", "report_findings", REPORT), Flux.just(done())));

        String output = events(submit(all("why?"))).stream().filter(PromptEvent.ToolResult.class::isInstance)
                .map(PromptEvent.ToolResult.class::cast).findFirst().orElseThrow().output();

        assertThat(output).startsWith("start xxx").endsWith("xxx end").contains("characters were cut here");
        assertThat(output.length()).isLessThan(BridgeUseCase.MAX_TOOL_OUTPUT_CHARS + 200);
        assertThat(BridgeUseCase.capped(ToolOutput.ok("short"))).isEqualTo(ToolOutput.ok("short"));
    }

    @Test
    void knowsTheWordDoneWhenItSeesIt() {
        assertThat(List.of("", "D", "do", "DONE", "done.", " Done\n", "\"DONE\"", "**DONE**", "`DONE`."))
                .allMatch(BridgeUseCase::couldBeDone);
        assertThat(List.of("Done with the first part", "Docker", "DONE: nothing else", "I am done", "No"))
                .noneMatch(BridgeUseCase::couldBeDone);
    }

    // ── what was picked in the prompt box ────────────────────────────────────

    @Test
    void whatWasPickedForASessionIsToldToTheModelAndStaysWithTheSession() {
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("Looking at checkout on east."), done()));
        PromptAccepted first = submit(all("why is checkout failing?").picking(List.of("checkout", " checkout ", ""), List.of("east")));
        events(first);
        // after the tools' guidance, before what the person typed
        assertThat(agent.runs.get(0).prompt())
                .containsSubsequence("Read the logs first.", "repos: checkout\n\nclusters: east", "The user's request:\nwhy is checkout failing?");

        // a message that names nothing keeps what the session has: Copilot is given it with the history,
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("Yes."), done()));
        events(submit(all("still failing?").in(first.conversation())));
        assertThat(agent.runs.get(1).prompt()).isEqualTo("still failing?");
        assertThat(agent.runs.get(1).history().get(0).text()).contains("repos: checkout", "clusters: east");

        // an agent that takes one text gets it written out,
        agent.reply(run -> Flux.just(done()));
        events(submit(all("and now?").withAgent("claude").in(first.conversation())));
        assertThat(agent.runs.get(2).prompt()).contains("repos: checkout", "clusters: east");

        // and picking again replaces what was picked of that kind only
        agent.reply(run -> Flux.just(done()));
        events(submit(all("look at pricing").picking(List.of("pricing"), null).in(first.conversation())));
        assertThat(agent.runs.get(3).history().get(0).text()).contains("repos: pricing", "clusters: east")
                .doesNotContain("repos: checkout");
        agent.reply(run -> Flux.just(done()));
        events(submit(all("without a cluster").picking(null, List.of()).in(first.conversation())));
        assertThat(agent.runs.get(4).history().get(0).text()).contains("repos: pricing").doesNotContain("clusters:");
    }

    @Test
    void aSkillGoesInFrontOfTheMessageItIsAttachedToAndNoFurther() {
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("Following the skill."), done()));
        PromptAccepted first = submit(all("look at checkout").withSkills(List.of("triage", "what-changed")));
        events(first);
        assertThat(agent.runs.get(0).prompt()).endsWith("The user's request:\nskills: triage, what-changed\n\nlook at checkout");

        agent.reply(run -> Flux.just(done()));
        events(submit(all("and the other pod?").in(first.conversation())));
        assertThat(agent.runs.get(1).prompt()).isEqualTo("and the other pod?");
        // the session remembers that the skill was given with the first message
        assertThat(agent.runs.get(1).history().get(0).text()).contains("skills: triage, what-changed");

        // a prompt without tools can carry picks too: they are all the guidance there is
        agent.reply(run -> Flux.just(done()));
        events(submit(new PromptRequest("hello", null, false, null).picking(List.of("checkout"), null).withSkills(List.of("triage"))));
        assertThat(agent.runs.get(2).prompt()).isEqualTo("repos: checkout\n\nThe user's request:\nskills: triage\n\nhello");
    }

    @Test
    void aPickThatDoesNotExistIsRefusedInWordsAndNothingIsSent() {
        assertThatThrownBy(() -> submit(all("hello").picking(List.of("checkout", "missing"), null)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("There is nothing named missing among the repos.");
        assertThatThrownBy(() -> submit(all("hello").withSkills(List.of("missing"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("skills");
        assertThatThrownBy(() -> submit(all("hello").withSkills(List.of("a", "b", "c", "d", "e", "f"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Attach at most 5 skills to one message.");
        // a skill is its text, so one that cannot be read stops the message
        assertThatThrownBy(() -> submit(all("hello").withSkills(List.of("broken")))).isInstanceOf(IllegalStateException.class);
        assertThat(agent.runs).isEmpty();

        BridgeUseCase bare = new BridgeUseCase(List.of(agent), agent, toolbelts, () -> null, new TickingClock());
        assertThatThrownBy(() -> bare.submit(all("hello").picking(null, List.of("east"))).block(WAIT))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("This app cannot take clusters with a prompt.");
    }

    @Test
    void picksThatCannotBeLookedUpAreStillNamedToTheModel() {
        agent.reply(run -> Flux.just(done()));
        events(submit(all("hello").picking(List.of("broken"), List.of("east"))));
        assertThat(agent.runs.get(0).prompt())
                .contains("The user picked these repos for this session: broken.", "clusters: east");
    }

    @Test
    void whereThePickedReposRunIsToldAfterTheReposAndClusters() {
        List<List<String>> asked = new ArrayList<>();
        useCase = scoped((repos, clusters) -> {
            asked.add(List.of(String.join(",", repos), String.join(",", clusters)));
            return Mono.just("On --context east, the picked repositories are deployed as: deployment/checkout\n");
        });
        agent.reply(run -> Flux.just(done()));
        events(submit(all("hello").picking(List.of("checkout"), List.of("east"))));

        assertThat(asked).containsExactly(List.of("checkout", "east"));
        assertThat(agent.runs.get(0).prompt()).contains("repos: checkout\n\nclusters: east\n\n"
                + "On --context east, the picked repositories are deployed as: deployment/checkout\n\nThe user's request:");

        // without both repositories and clusters there is nothing to ask
        agent.reply(run -> Flux.just(done()));
        events(submit(all("hello").picking(List.of("checkout"), null)));
        assertThat(asked).hasSize(1);
        assertThat(agent.runs.get(1).prompt()).doesNotContain("deployed as");
    }

    @Test
    void whereThePickedReposRunNeverStopsAPrompt() {
        useCase = scoped((repos, clusters) -> Mono.error(new IllegalStateException("git on fire")));
        agent.reply(run -> Flux.just(done()));
        events(submit(all("hello").picking(List.of("checkout"), List.of("east"))));
        assertThat(agent.runs.get(0).prompt()).contains("repos: checkout\n\nclusters: east\n\nThe user's request:");

        useCase = scoped((repos, clusters) -> Mono.empty());
        agent.reply(run -> Flux.just(done()));
        events(submit(all("hello").picking(List.of("checkout"), List.of("east"))));
        assertThat(agent.runs.get(1).prompt()).contains("repos: checkout\n\nclusters: east\n\nThe user's request:");
    }

    private BridgeUseCase scoped(ScopePort scope) {
        return new BridgeUseCase(List.of(agent), agent, toolbelts,
                List.of(picks(SelectionPort.REPOS), picks(SelectionPort.CLUSTERS), picks(SelectionPort.SKILLS)), scope,
                () -> null, SessionStorePort.NONE, ImageStorePort.NONE, new TickingClock());
    }

    // ── a session is kept ────────────────────────────────────────────────────

    /** The app as it comes up over what an earlier one left in the store. */
    private BridgeUseCase startedOver(SessionStorePort store, ScriptedAgent stood) {
        BridgeUseCase started = new BridgeUseCase(List.of(stood), stood, toolbelts,
                List.of(picks(SelectionPort.REPOS), picks(SelectionPort.CLUSTERS), picks(SelectionPort.SKILLS)),
                () -> null, store, new TickingClock());
        started.saver = Schedulers.immediate();
        started.saveEvery = Duration.ZERO;
        return started;
    }

    @Test
    void aSessionIsWrittenDownWithWhatWasAskedAndWhatWasShown() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        agent.reply(run -> Flux.concat(
                Flux.just(new PromptEvent.Chunk("Looking "), new PromptEvent.Chunk("at the logs.")),
                run.call("c1", "get_pod_logs", Map.of("pod", "checkout")),
                run.call("c2", SessionToolbeltAdapter.REPORT_FINDINGS, REPORT),
                Flux.just(done())));

        PromptAccepted accepted = submit(all("Why is checkout failing?\nIt started this morning."));
        events(accepted);

        SavedSession kept = store.load(accepted.conversation()).orElseThrow();
        assertThat(kept.summary().title()).isEqualTo("Why is checkout failing?");
        assertThat(kept.summary().messages()).isEqualTo(1);
        assertThat(kept.summary().state()).isEqualTo(SessionSummary.FINDINGS);
        assertThat(kept.summary().agent()).isEqualTo("Copilot");
        SavedTurn turn = kept.turns().get(0);
        assertThat(turn.id()).isEqualTo(accepted.id());
        assertThat(turn.prompt()).startsWith("Why is checkout failing?");
        // the pieces of one reply are kept as one text
        assertThat(turn.events().get(0)).isEqualTo(new PromptEvent.Chunk("Looking at the logs."));
        assertThat(turn.events()).hasAtLeastOneElementOfType(PromptEvent.ToolResult.class)
                .hasAtLeastOneElementOfType(PromptEvent.Reported.class);
        assertThat(turn.events().get(turn.events().size() - 1)).isInstanceOf(PromptEvent.Done.class);
        // when each thing happened is kept with it, so "Worked for" can still be told after a restart
        assertThat(turn.times()).hasSameSizeAs(turn.events()).isSorted();
        // and the model's side of it is there for the next message
        assertThat(kept.transcript()).extracting(Message::role).startsWith(Message.USER, Message.ASSISTANT);
        // written when the prompt was accepted, and again when it ended
        assertThat(store.saves).isGreaterThanOrEqualTo(2);
    }

    @Test
    void afterARestartASessionCarriesOnWithEverythingSaidInIt() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        agent.reply(run -> Flux.concat(
                run.call("c1", "get_pod_logs", Map.of("pod", "checkout")),
                Flux.just(new PromptEvent.Chunk("Pricing refuses connections."), done())));
        PromptAccepted first = submit(all("Why is checkout failing?").picking(List.of("checkout"), List.of("prod")));
        events(first);

        ScriptedAgent after = new ScriptedAgent();
        useCase = startedOver(store, after);
        after.reply(run -> Flux.just(new PromptEvent.Chunk("Line 42."), done()));
        PromptAccepted second = submit(all("which line?").in(first.conversation()));
        events(second);

        assertThat(second.conversation()).isEqualTo(first.conversation());
        AgentRun carried = after.runs.get(0);
        assertThat(carried.history()).extracting(Message::text).anyMatch(text -> text.contains("Why is checkout failing?"))
                .anyMatch(text -> text.contains("Pricing refuses connections."));
        assertThat(carried.history()).flatExtracting(Message::results).extracting(Message.Result::content)
                .contains(logOutput);
        // what was picked for the session is still its own
        SavedSession kept = store.load(first.conversation()).orElseThrow();
        assertThat(kept.summary().repos()).containsExactly("checkout");
        assertThat(kept.summary().clusters()).containsExactly("prod");
        assertThat(kept.turns()).extracting(SavedTurn::prompt).containsExactly("Why is checkout failing?", "which line?");
    }

    @Test
    void anAgentsOwnConversationIsStillResumedAfterARestart() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("hello"), done("claude-1")));
        PromptAccepted first = submit(all("hello").withAgent("claude"));
        events(first);

        ScriptedAgent after = new ScriptedAgent();
        useCase = startedOver(store, after);
        events(submit(all("and now?").withAgent("claude").in(first.conversation())));

        assertThat(after.runs.get(0).session()).isEqualTo("claude-1");
    }

    @Test
    void aPromptTheAppWentAwayOnIsShownAsInterruptedAndTheSessionCanGoOn() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        agent.reply(run -> Flux.concat(Flux.just(new PromptEvent.Chunk("thinking")), Flux.never()));
        PromptAccepted first = submit(all("why is checkout failing?"));
        // the app is gone before the answer ends; all it wrote down is that the prompt was asked

        ScriptedAgent after = new ScriptedAgent();
        useCase = startedOver(store, after);
        SessionSummary listed = useCase.sessions().block(WAIT).sessions().get(0);
        assertThat(listed.id()).isEqualTo(first.conversation());
        assertThat(listed.state()).isEqualTo(SessionSummary.INTERRUPTED);

        SessionDetail opened = useCase.session(first.conversation()).block(WAIT);
        assertThat(opened.activeTurn()).isNull();
        assertThat(last(opened.turns().get(0).events(), PromptEvent.Error.class).code()).isEqualTo(SavedTurn.INTERRUPTED_CODE);

        after.reply(run -> Flux.just(new PromptEvent.Chunk("Here."), done()));
        events(submit(all("try again").in(first.conversation())));
        assertThat(useCase.sessions().block(WAIT).sessions().get(0).state()).isEqualTo(SessionSummary.ANSWERED);
    }

    @Test
    void aQuestionIsWrittenDownAtOnceHoweverLatelyTheSessionWasSaved() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        // as in the running app: between two tool results, at most one save every few seconds
        useCase.saveEvery = Duration.ofHours(1);
        agent.reply(run -> Flux.concat(
                run.call("c1", "get_pod_logs", Map.of("pod", "checkout")),
                run.call("q1", SessionToolbeltAdapter.ASK_USER, Map.of("question", "Which environment?")),
                Flux.just(done())));
        PromptAccepted accepted = submit(all("look into it"));
        useCase.events(accepted.id()).filter(PromptEvent.Question.class::isInstance).blockFirst(WAIT);

        // the person may answer in an hour, or close the laptop: what is on disk already has the question
        SavedSession kept = store.load(accepted.conversation()).orElseThrow();
        assertThat(kept.summary().state()).isEqualTo(SessionSummary.WAITING);
        assertThat(kept.turns().get(0).events()).hasAtLeastOneElementOfType(PromptEvent.Question.class)
                .hasAtLeastOneElementOfType(PromptEvent.ToolResult.class);

        useCase.answer(accepted.id(), "q1", "prod").block(WAIT);
        events(accepted);
    }

    @Test
    void aSessionThatIsAnsweringIsListedAsWorkingAndItsEventsAreLeftToTheStream() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        agent.reply(run -> Flux.just(new PromptEvent.Chunk("done"), done()));
        PromptAccepted first = submit(all("hello"));
        events(first);
        agent.reply(run -> Flux.concat(
                run.call("q1", SessionToolbeltAdapter.ASK_USER, Map.of("question", "Which environment?")),
                Flux.just(done())));
        PromptAccepted second = submit(all("look into it").in(first.conversation()));
        useCase.events(second.id()).filter(PromptEvent.Question.class::isInstance).blockFirst(WAIT);

        assertThat(useCase.sessions().block(WAIT).sessions().get(0).state()).isEqualTo(SessionSummary.WAITING);
        SessionDetail opened = useCase.session(first.conversation()).block(WAIT);
        assertThat(opened.activeTurn()).isEqualTo(second.id());
        assertThat(opened.turns().get(0).events()).isNotEmpty();
        // the page follows the prompt being answered from its start, so it is not handed a copy to show twice
        assertThat(opened.turns().get(1).events()).isEmpty();
        assertThat(opened.summary().messages()).isEqualTo(2);

        useCase.answer(second.id(), "q1", "prod").block(WAIT);
        events(second);
        assertThat(useCase.sessions().block(WAIT).sessions().get(0).state()).isEqualTo(SessionSummary.ANSWERED);
    }

    @Test
    void sessionsAreListedNewestFirst() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        PromptAccepted older = submit(all("the older one"));
        events(older);
        PromptAccepted newer = submit(all("the newer one"));
        events(newer);
        assertThat(useCase.sessions().block(WAIT).sessions()).extracting(SessionSummary::title)
                .containsExactly("the newer one", "the older one");

        events(submit(all("more").in(older.conversation())));
        assertThat(useCase.sessions().block(WAIT).sessions()).extracting(SessionSummary::title)
                .containsExactly("the older one", "the newer one");
        // the same after a restart, from the store alone
        assertThat(startedOver(store, new ScriptedAgent()).sessions().block(WAIT).sessions()).extracting(SessionSummary::title)
                .containsExactly("the older one", "the newer one");
    }

    @Test
    void aSessionCanBeDeletedButNotWhileItAnswers() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        agent.reply(run -> Flux.concat(Flux.just(new PromptEvent.Chunk("thinking")), Flux.never()));
        PromptAccepted accepted = submit(all("why is checkout failing?"));
        String id = accepted.conversation();

        assertThatThrownBy(() -> useCase.forget(id).block(WAIT)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        useCase.cancel(accepted.id()).block(WAIT);
        events(accepted);
        assertThat(store.load(id).orElseThrow().summary().state()).isEqualTo(SessionSummary.STOPPED);

        useCase.forget(id).block(WAIT);
        assertThat(store.load(id)).isEmpty();
        assertThat(useCase.sessions().block(WAIT).sessions()).isEmpty();
        for (Runnable gone : List.<Runnable>of(() -> useCase.session(id).block(WAIT), () -> useCase.forget(id).block(WAIT),
                () -> submit(all("still there?").in(id)))) {
            assertThatThrownBy(gone::run).isInstanceOfSatisfying(ResponseStatusException.class,
                    e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
        }
    }

    @Test
    void aLongInvestigationIsWrittenDownAsItGoes() {
        MemoryStore store = new MemoryStore();
        useCase = startedOver(store, agent);
        Sinks.Empty<Void> hold = Sinks.empty();
        agent.reply(run -> Flux.concat(
                run.call("c1", "get_pod_logs", Map.of("pod", "a")),
                run.call("c2", "get_pod_logs", Map.of("pod", "b")),
                run.call("c3", "get_pod_logs", Map.of("pod", "c")),
                run.call("c4", "get_pod_logs", Map.of("pod", "d")),
                run.call("c5", "get_pod_logs", Map.of("pod", "e")),
                hold.asMono().thenMany(Flux.just(done()))));
        PromptAccepted accepted = submit(all("look at every pod"));
        useCase.events(accepted.id()).filter(event -> event instanceof PromptEvent.ToolResult result && result.callId().equals("c5"))
                .blockFirst(WAIT);

        // still answering, and what it has found so far is already in the store
        SavedSession soFar = store.load(accepted.conversation()).orElseThrow();
        assertThat(soFar.summary().state()).isEqualTo(SessionSummary.WORKING);
        assertThat(soFar.turns().get(0).events()).hasAtLeastOneElementOfType(PromptEvent.ToolResult.class);

        hold.tryEmitEmpty();
        events(accepted);
        assertThat(store.load(accepted.conversation()).orElseThrow().summary().state()).isEqualTo(SessionSummary.ANSWERED);
    }

    @Test
    void withoutAStoreSessionsLastAsLongAsTheAppRuns() {
        events(submit(all("hello")));
        assertThat(useCase.sessions().block(WAIT).sessions()).extracting(SessionSummary::title).containsExactly("hello");
        assertThat(useCase.sessions().block(WAIT).folder()).isNull();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Keeps sessions the way the disk does: as JSON, so what comes back is what could be read back. */
    private static final class MemoryStore implements SessionStorePort {
        private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        private final Map<String, String> files = new ConcurrentHashMap<>();
        volatile int saves;

        @Override
        public void save(SavedSession session) {
            try {
                files.put(session.summary().id(), mapper.writeValueAsString(session));
                saves++;
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Optional<SavedSession> load(String id) {
            String file = files.get(id);
            try {
                return file == null ? Optional.empty() : Optional.of(mapper.readValue(file, SavedSession.class));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public List<SessionSummary> list() {
            return files.keySet().stream().map(id -> load(id).orElseThrow().summary()).toList();
        }

        @Override
        public boolean delete(String id) {
            return files.remove(id) != null;
        }

        @Override
        public String place() {
            return "memory";
        }
    }

    private static PromptRequest all(String prompt) {
        return new PromptRequest(prompt, null, false, ALL);
    }

    private static PromptEvent.Done done() {
        return new PromptEvent.Done("m", 1, null);
    }

    private static PromptEvent.Done done(String session) {
        return new PromptEvent.Done("m", 0, null, session);
    }

    private PromptAccepted submit(PromptRequest request) {
        return useCase.submit(request).block(WAIT);
    }

    private List<PromptEvent> events(PromptAccepted accepted) {
        return useCase.events(accepted.id()).collectList().block(WAIT);
    }

    /** Sends the prompt to a fresh session whose first run plays {@code reply}; later runs just end. */
    private void assertRuns(int expected, PromptRequest request, Function<Run, Flux<PromptEvent>> reply) {
        agent.runs.clear();
        agent.replies.clear();
        agent.reply(reply);
        events(submit(request));
        assertThat(agent.runs).as(request.prompt() + " / " + request.toolset()).hasSize(expected);
    }

    /** What a tool call of the run returned to the model. */
    private static PromptEvent.ToolResult result(List<PromptEvent> events, String callId) {
        return events.stream().filter(PromptEvent.ToolResult.class::isInstance).map(PromptEvent.ToolResult.class::cast)
                .filter(result -> result.callId().equals(callId)).findFirst().orElseThrow();
    }

    private static <T> T last(List<PromptEvent> events, Class<T> type) {
        List<T> matching = events.stream().filter(type::isInstance).map(type::cast).toList();
        assertThat(matching).isNotEmpty();
        return matching.get(matching.size() - 1);
    }

    private static int count(String text, String part) {
        return text.split(java.util.regex.Pattern.quote(part), -1).length - 1;
    }

    /** One run of the stand-in agent: what it was handed, and a way to call a tool as an agent would. */
    private record Run(AgentRun request, AgentPort.ToolExecutor executor) {

        /** The call, whatever the app emits while it runs, then its result: as the real adapter does it. */
        Flux<PromptEvent> call(String callId, String name, Map<String, Object> input) {
            return Flux.create(sink -> {
                sink.next(new PromptEvent.ToolCall(callId, name, input));
                AgentPort.ToolContext context = new AgentPort.ToolContext() {
                    @Override
                    public void emit(PromptEvent event) {
                        sink.next(event);
                    }

                    @Override
                    public Mono<ToolOutput> invokeRemote(String tool, Map<String, Object> toolInput) {
                        return Mono.just(ToolOutput.ok("remote output"));
                    }
                };
                executor.execute(callId, name, input, context)
                        .defaultIfEmpty(ToolOutput.ok(""))
                        .subscribe(output -> {
                            sink.next(new PromptEvent.ToolResult(callId, name, output.content(), output.outcome()));
                            sink.complete();
                        });
            });
        }
    }

    /** Plays back one scripted reply per run, and keeps what each run was handed. */
    private static final class ScriptedAgent implements AgentPort, BridgePort {
        final List<AgentRun> runs = new ArrayList<>();
        final Deque<Function<Run, Flux<PromptEvent>>> replies = new ArrayDeque<>();

        void reply(Function<Run, Flux<PromptEvent>> reply) {
            replies.add(reply);
        }

        @Override
        public BridgeStatus status() {
            return new BridgeStatus(true, 1, Instant.EPOCH, false, Map.of(), List.of(), "token");
        }

        @Override
        public List<AgentInfo> agents() {
            // Copilot takes the history of a session; Claude keeps its own, or is sent one text
            return List.of(
                    new AgentInfo("copilot", "Copilot", true, null,
                            List.of(new ModelInfo("gpt", "GPT", "copilot", "gpt", "1", 64_000)), Map.of(), true),
                    new AgentInfo("claude", "Claude", true, null, List.of(), Map.of(), false));
        }

        @Override
        public List<BridgeTool> tools() {
            return List.of();
        }

        @Override
        public Flux<PromptEvent> run(AgentRun run, ToolExecutor toolExecutor) {
            runs.add(run);
            Function<Run, Flux<PromptEvent>> reply = replies.poll();
            // a run nobody scripted ends at once, saying nothing
            return reply == null ? Flux.just(new PromptEvent.Done("m", 0, null)) : reply.apply(new Run(run, toolExecutor));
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
