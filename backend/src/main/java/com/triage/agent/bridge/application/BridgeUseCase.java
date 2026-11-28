package com.triage.agent.bridge.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.BridgeTool;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.StructuredAnswer;
import com.triage.agent.bridge.domain.ToolChoice;
import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.bridge.domain.Toolset;
import com.triage.agent.bridge.domain.VsCodeToolPolicy;
import com.triage.agent.bridge.ports.inbound.BridgeInboundPort;
import com.triage.agent.bridge.ports.outbound.CopilotBridgePort;
import com.triage.agent.bridge.ports.outbound.CopilotBridgePort.ToolContext;
import com.triage.agent.bridge.ports.outbound.CopilotBridgePort.ToolExecutor;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;
import com.triage.agent.shared.OutputRedactor;

import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Sends a prompt to Copilot through the bridge and turns the reply into a replayable stream of
 * {@link PromptEvent}s: the raw chunks, any tool activity, the parsed structured answer when one
 * was asked for, and a final Done or Error.
 *
 * <p>Every tool call passes through here before anything runs. Calls that only read go straight
 * through; the others wait for the person's approval, which auto-run gives except for the calls
 * the toolset marks as always asking.
 */
@Slf4j
@Service
public class BridgeUseCase implements BridgeInboundPort {

    /** Id of the toolset whose tools run in VS Code: its own tools and the bridge's command tool. */
    public static final String VSCODE_TOOLSET = "vscode";

    static final int MAX_PROMPT_CHARS = 20_000;
    static final int KEPT_RUNS = 50;
    static final int VSCODE_TOOL_ROUNDS = 30;
    static final int CHOICE_DESCRIPTION_CHARS = 240;
    /** Longest silence tolerated from the agent before the run is failed. */
    static final Duration IDLE_TIMEOUT = Duration.ofMinutes(5);
    static final Duration KEEP_ALIVE_EVERY = Duration.ofMinutes(1);

    static final String DENIED_TEXT = "DENIED: the user did not approve this call, so nothing was run. Do not try the "
            + "same thing another way. Carry on without it, or say what you could not do.";
    static final String UNANSWERED_TEXT = "DENIED: the user did not answer the approval request in time, so nothing "
            + "was run. Carry on without it, or say what you could not do.";

    static final String VSCODE_INSTRUCTIONS = """
            You are working with the user through the Triage Agent app, on their own machine. You can call the \
            tools listed with this request.
            - triage_run_command runs one shell command and returns its output. Every call is a new shell.
            - Tools that only read run straight away. Anything else may wait for the user's approval in the app, \
            which can take a while.
            - A result that starts with DENIED means the user said no. Do not try the same thing another way.
            - Prefer commands that only look: ls, cat, grep, git status, git log, oc get, oc describe, oc logs. \
            Do not delete files, push, or change a cluster unless the user asked for exactly that.
            - Never print credentials: no tokens, passwords, private keys or kubeconfig contents.
            - Some of VS Code's tools only work inside VS Code's own chat. If one fails that way, use \
            triage_run_command instead.
            - Say what you ran, and quote the lines your conclusion rests on.""";

    private final CopilotBridgePort bridge;
    private final List<ToolbeltPort> toolbelts;
    private final Clock clock;
    /** How long a tool call waits for the person before it counts as denied. */
    Duration approvalTimeout = Duration.ofMinutes(30);

    /** Recent runs, oldest evicted first. Each stream replays from the start for late subscribers. */
    private final Map<String, Run> runs = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Run> eldest) {
            return size() > KEPT_RUNS;
        }
    });

    private enum Verdict {
        APPROVED, DENIED, TIMED_OUT, CANCELLED
    }

    private record Run(Flux<PromptEvent> events, Sinks.Empty<Void> cancel, AtomicBoolean cancelled,
            Map<String, Sinks.One<Verdict>> approvals) {
    }

    /** The tools of one run, wherever they execute. */
    private interface ActiveTools {

        List<ToolDefinition> definitions();

        int maxToolRounds();

        ToolRisk risk(String name, Map<String, Object> input);

        Mono<ToolOutput> call(String name, Map<String, Object> input, ToolContext context);
    }

    public BridgeUseCase(CopilotBridgePort bridge, List<ToolbeltPort> toolbelts, Clock clock) {
        this.bridge = bridge;
        this.toolbelts = List.copyOf(toolbelts);
        this.clock = clock;
    }

    @Override
    public BridgeStatus status() {
        return bridge.status();
    }

    @Override
    public List<Toolset> toolsets() {
        List<Toolset> sets = new ArrayList<>();
        for (ToolbeltPort toolbelt : toolbelts) {
            sets.add(Toolset.fixed(toolbelt.id(), toolbelt.label(), toolbelt.description(), toolbelt.tools()));
        }
        List<BridgeTool> remote = bridge.tools();
        if (!remote.isEmpty()) {
            List<ToolChoice> choices = remote.stream()
                    .map(tool -> new ToolChoice(tool.name(), shorten(tool.description()), tool.source(),
                            VsCodeToolPolicy.readOnly(tool.name()) ? ToolRisk.NONE : ToolRisk.ASK,
                            VsCodeToolPolicy.selectedByDefault(tool)))
                    .toList();
            sets.add(new Toolset(VSCODE_TOOLSET, "VS Code tools and shell commands",
                    "The model can run shell commands on your Mac and use VS Code's own tools. Anything that is not "
                            + "read-only waits for your approval, unless auto-run is on.",
                    List.of(), true, choices));
        }
        return List.copyOf(sets);
    }

    @Override
    public Mono<PromptAccepted> submit(PromptRequest request) {
        return Mono.defer(() -> {
            validate(request);
            String toolset = request.toolset();
            if (toolset == null || toolset.isBlank() || toolset.equals("none")) {
                return Mono.just(start(request, null, ""));
            }
            if (toolset.equals(VSCODE_TOOLSET)) {
                return Mono.just(start(request, vsCodeTools(request.tools()), VSCODE_INSTRUCTIONS));
            }
            ToolbeltPort toolbelt = toolbelts.stream().filter(candidate -> candidate.id().equals(toolset)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown toolset: " + toolset));
            // a toolbelt that cannot describe itself must not stop the prompt from being sent
            return toolbelt.instructions().defaultIfEmpty("").onErrorReturn("")
                    .map(instructions -> start(request, appTools(toolbelt), instructions));
        });
    }

    private void validate(PromptRequest request) {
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
    }

    /** Tools this app runs itself. */
    private static ActiveTools appTools(ToolbeltPort toolbelt) {
        return new ActiveTools() {
            @Override
            public List<ToolDefinition> definitions() {
                return toolbelt.tools();
            }

            @Override
            public int maxToolRounds() {
                return toolbelt.maxToolRounds();
            }

            @Override
            public ToolRisk risk(String name, Map<String, Object> input) {
                return toolbelt.risk(name, input);
            }

            @Override
            public Mono<ToolOutput> call(String name, Map<String, Object> input, ToolContext context) {
                return toolbelt.call(name, input);
            }
        };
    }

    /**
     * Tools that run in VS Code.
     *
     * @param wanted the names the person chose, or null for the default selection
     */
    private ActiveTools vsCodeTools(List<String> wanted) {
        List<BridgeTool> available = bridge.tools();
        if (available.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "VS Code offers no tools. Install Triage Bridge "
                    + "0.0.3 or later, and check the VS Code setting triageBridge.allowTools.");
        }
        List<BridgeTool> selected = available.stream()
                .filter(tool -> wanted == null ? VsCodeToolPolicy.selectedByDefault(tool) : wanted.contains(tool.name()))
                .toList();
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("Choose at least one tool that VS Code offers.");
        }
        if (selected.size() > VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT) {
            throw new IllegalArgumentException("Choose at most " + VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT
                    + " tools. " + selected.size() + " are selected.");
        }
        List<ToolDefinition> definitions = selected.stream().map(BridgeTool::definition).toList();
        Set<String> names = selected.stream().map(BridgeTool::name).collect(Collectors.toUnmodifiableSet());
        return new ActiveTools() {
            @Override
            public List<ToolDefinition> definitions() {
                return definitions;
            }

            @Override
            public int maxToolRounds() {
                return VSCODE_TOOL_ROUNDS;
            }

            @Override
            public ToolRisk risk(String name, Map<String, Object> input) {
                // a tool that was not offered is refused in call(), so there is nothing to approve
                return names.contains(name) ? VsCodeToolPolicy.risk(name, input) : ToolRisk.none();
            }

            @Override
            public Mono<ToolOutput> call(String name, Map<String, Object> input, ToolContext context) {
                if (!names.contains(name)) {
                    return Mono.just(ToolOutput.failed("The tool " + name + " was not offered for this prompt."));
                }
                return context.invokeRemote(name, input)
                        .map(output -> new ToolOutput(OutputRedactor.redact(output.content()), output.outcome()));
            }
        };
    }

    private PromptAccepted start(PromptRequest request, ActiveTools tools, String instructions) {
        String id = UUID.randomUUID().toString();
        String modelId = request.modelId() == null || request.modelId().isBlank() ? null : request.modelId();
        AgentRun run = new AgentRun(id, compose(request, instructions), modelId,
                tools == null ? List.of() : tools.definitions(), tools == null ? 0 : tools.maxToolRounds());

        Instant started = clock.instant();
        StringBuilder answer = new StringBuilder();
        Sinks.Empty<Void> cancel = Sinks.empty();
        AtomicBoolean cancelled = new AtomicBoolean();
        Map<String, Sinks.One<Verdict>> approvals = new ConcurrentHashMap<>();
        ToolExecutor executor = tools == null
                ? (callId, name, input, context) -> Mono.just(ToolOutput.failed("No tools were offered for this prompt."))
                : (callId, name, input, context) -> gated(id, tools, request.autoRun(), approvals, callId, name, input,
                        context);

        Flux<PromptEvent> events = bridge.run(run, executor)
                .timeout(IDLE_TIMEOUT)
                .filter(event -> !(event instanceof PromptEvent.KeepAlive))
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
                // nobody can answer an approval question once the run is over
                .doFinally(signal -> approvals.values().forEach(verdict -> verdict.tryEmitValue(Verdict.CANCELLED)))
                .replay()
                .autoConnect(0);

        runs.put(id, new Run(events, cancel, cancelled, approvals));
        return new PromptAccepted(id);
    }

    /** Runs the call, after the person's approval when its risk asks for one. */
    private Mono<ToolOutput> gated(String runId, ActiveTools tools, boolean autoRun,
            Map<String, Sinks.One<Verdict>> approvals, String callId, String name, Map<String, Object> input,
            ToolContext context) {
        ToolRisk risk = tools.risk(name, input);
        Mono<ToolOutput> work;
        if (!risk.needsApproval()) {
            work = tools.call(name, input, context);
        } else if (autoRun && ToolRisk.ASK.equals(risk.level())) {
            log.info("tool approved by auto-run run={} tool={} input={}", runId, name, brief(input));
            context.emit(new PromptEvent.ApprovalResolved(callId, true, PromptEvent.ApprovalResolved.BY_AUTO_RUN));
            work = tools.call(name, input, context);
        } else {
            Sinks.One<Verdict> verdict = Sinks.one();
            approvals.put(callId, verdict);
            log.info("tool waits for approval run={} tool={} level={} input={}", runId, name, risk.level(), brief(input));
            context.emit(new PromptEvent.ApprovalRequested(callId, risk.level(), risk.reason()));
            work = verdict.asMono()
                    .timeout(approvalTimeout, Mono.just(Verdict.TIMED_OUT))
                    .doFinally(signal -> approvals.remove(callId, verdict))
                    .flatMap(answer -> {
                        log.info("tool approval {} run={} tool={}", answer, runId, name);
                        return switch (answer) {
                            case APPROVED -> {
                                context.emit(new PromptEvent.ApprovalResolved(callId, true,
                                        PromptEvent.ApprovalResolved.BY_PERSON));
                                yield tools.call(name, input, context);
                            }
                            case DENIED -> {
                                context.emit(new PromptEvent.ApprovalResolved(callId, false,
                                        PromptEvent.ApprovalResolved.BY_PERSON));
                                yield Mono.just(new ToolOutput(DENIED_TEXT, ToolOutput.DENIED));
                            }
                            case TIMED_OUT -> {
                                context.emit(new PromptEvent.ApprovalResolved(callId, false,
                                        PromptEvent.ApprovalResolved.BY_TIMEOUT));
                                yield Mono.just(new ToolOutput(UNANSWERED_TEXT, ToolOutput.DENIED));
                            }
                            case CANCELLED -> Mono.just(new ToolOutput(DENIED_TEXT, ToolOutput.DENIED));
                        };
                    });
        }
        // a long command, or a person who takes a while to answer, must not look like a hung agent
        return Mono.using(
                () -> Flux.interval(KEEP_ALIVE_EVERY).subscribe(tick -> context.emit(new PromptEvent.KeepAlive())),
                ticker -> work,
                Disposable::dispose);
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

    @Override
    public Mono<Void> decide(String id, String callId, boolean approve) {
        return Mono.fromRunnable(() -> {
            Run run = runs.get(id);
            Sinks.One<Verdict> verdict = run == null ? null : run.approvals().remove(callId);
            if (verdict == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "No approval is waiting for this tool call. It may have been answered already.");
            }
            verdict.tryEmitValue(approve ? Verdict.APPROVED : Verdict.DENIED);
        });
    }

    /** The exact text sent to the model: tool guidance, the person's prompt, then the answer contract. */
    static String compose(PromptRequest request, String instructions) {
        StringBuilder text = new StringBuilder();
        if (instructions != null && !instructions.isBlank()) {
            text.append(instructions.strip()).append("\n\n");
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

    private static String shorten(String description) {
        String text = description == null ? "" : description.strip().replaceAll("\\s+", " ");
        return text.length() <= CHOICE_DESCRIPTION_CHARS ? text : text.substring(0, CHOICE_DESCRIPTION_CHARS - 1) + "…";
    }

    /** Enough of a tool's input for the audit log, on one line. */
    private static String brief(Map<String, Object> input) {
        String text = OutputRedactor.redact(String.valueOf(input)).replaceAll("\\s+", " ");
        return text.length() <= 300 ? text : text.substring(0, 300) + "…";
    }
}
