package com.triage.agent.bridge.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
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
import com.triage.agent.bridge.ports.outbound.AgentPort;
import com.triage.agent.bridge.ports.outbound.AgentPort.ToolContext;
import com.triage.agent.bridge.ports.outbound.AgentPort.ToolExecutor;
import com.triage.agent.bridge.ports.outbound.BridgePort;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;
import com.triage.agent.bridge.ports.outbound.WorkFolderPort;
import com.triage.agent.shared.OutputRedactor;

import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

/**
 * Sends a prompt to the chosen agent and turns the reply into a replayable stream of
 * {@link PromptEvent}s: the raw chunks, any tool activity, the parsed structured answer when one
 * was asked for, and a final Done or Error.
 *
 * <p>Everything here is the same whichever agent answers. An agent is only an {@link AgentPort}:
 * it takes the prompt and the tools on offer, and hands every tool call back to this class.
 *
 * <p>A prompt normally carries every tool at once (the {@code all} toolset): the tools this app
 * runs itself, the bridge's command tool and VS Code's own tools. The model picks; the person does
 * not have to.
 *
 * <p>Every tool call passes through here before anything runs. Calls that only read go straight
 * through; the others wait for the person's approval, which auto-run gives except for the calls
 * marked as always asking.
 */
@Slf4j
@Service
public class BridgeUseCase implements BridgeInboundPort {

    /** Id of the toolset that offers everything: the app's own tools and the ones that run in VS Code. */
    public static final String ALL_TOOLSET = "all";
    /** Id of the toolset whose tools run in VS Code: its own tools and the bridge's command tool. */
    public static final String VSCODE_TOOLSET = "vscode";

    static final String SOURCE_APP = "app";
    /** Put before the person's own words when guidance comes first, so the two cannot be confused. */
    static final String REQUEST_MARKER = "The user's request:";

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

    static final String ALL_HEADER = """
            You are working with the user through the Triage Agent app, on their own Mac, to triage problems in \
            their services and OpenShift clusters. Every tool listed with this request is available to you. Pick \
            the ones that fit the question, and answer directly when it needs none.""";

    static final String VSCODE_INSTRUCTIONS = """
            You are working with the user through the Triage Agent app, on their own machine. You can call the \
            tools listed with this request.
            """ + vsCodeRules();

    static final String PREFER_RUN_OC = "- To look at a cluster, use run_oc rather than a shell command: it "
            + "never waits for approval.";

    private static String vsCodeRules() {
        return """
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
    }

    private final List<AgentPort> agentPorts;
    private final BridgePort bridge;
    private final List<ToolbeltPort> toolbelts;
    private final WorkFolderPort workFolder;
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

    /**
     * One tool that can be offered with a prompt.
     *
     * @param owner the toolbelt that runs it in this app, or null when VS Code runs it
     */
    private record Offer(ToolDefinition definition, String source, ToolbeltPort owner) {

        String name() {
            return definition.name();
        }

        boolean remote() {
            return owner == null;
        }
    }

    /** The agent a prompt goes to, and the port that reaches it. */
    private record Chosen(AgentPort port, AgentInfo agent) {
    }

    public BridgeUseCase(List<AgentPort> agentPorts, BridgePort bridge, List<ToolbeltPort> toolbelts,
            WorkFolderPort workFolder, Clock clock) {
        this.agentPorts = List.copyOf(agentPorts);
        this.bridge = bridge;
        this.toolbelts = List.copyOf(toolbelts);
        this.workFolder = workFolder;
        this.clock = clock;
    }

    @Override
    public BridgeStatus status() {
        return bridge.status().withAgents(agentPorts.stream().flatMap(port -> port.agents().stream()).toList());
    }

    @Override
    public Mono<Void> refreshAgents() {
        return Mono.fromRunnable(() -> agentPorts.forEach(AgentPort::refreshAgents));
    }

    @Override
    public List<Toolset> toolsets() {
        List<Toolset> sets = new ArrayList<>();
        List<Offer> everything = everything();
        List<ToolChoice> all = new ArrayList<>();
        for (int i = 0; i < everything.size(); i++) {
            // past the most a model accepts, a tool is listed but off until the person frees a place
            all.add(choice(everything.get(i), i < VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT));
        }
        sets.add(new Toolset(ALL_TOOLSET, "All tools",
                "Every tool is offered and the model picks what it needs. Looking runs straight away; anything "
                        + "that changes something waits for your approval, unless auto-run is on.",
                List.of(), true, List.copyOf(all)));
        for (ToolbeltPort toolbelt : toolbelts) {
            sets.add(Toolset.fixed(toolbelt.id(), toolbelt.label(), toolbelt.description(), toolbelt.tools()));
        }
        List<Offer> remote = remoteOffers();
        if (!remote.isEmpty()) {
            List<ToolChoice> choices = remote.stream()
                    .map(offer -> choice(offer, VsCodeToolPolicy.selectedByDefault(offer.name())))
                    .toList();
            sets.add(new Toolset(VSCODE_TOOLSET, "VS Code tools and shell commands",
                    "The model can run shell commands on your Mac and use VS Code's own tools. Anything that is not "
                            + "read-only waits for your approval, unless auto-run is on.",
                    List.of(), true, choices));
        }
        return List.copyOf(sets);
    }

    private static ToolChoice choice(Offer offer, boolean selected) {
        boolean asks = offer.remote() && !VsCodeToolPolicy.readOnly(offer.name());
        return new ToolChoice(offer.name(), shorten(offer.definition().description()), offer.source(),
                asks ? ToolRisk.ASK : ToolRisk.NONE, selected);
    }

    /** The tools of the toolbelts that take part in the {@code all} toolset, in toolbelt order. */
    private List<Offer> appOffers() {
        List<Offer> offers = new ArrayList<>();
        for (ToolbeltPort toolbelt : toolbelts) {
            if (toolbelt.inAll()) {
                toolbelt.tools().forEach(tool -> offers.add(new Offer(tool, SOURCE_APP, toolbelt)));
            }
        }
        return offers;
    }

    /** What the connected VS Code window can run, in the order it listed them. */
    private List<Offer> remoteOffers() {
        String folder = workFolder.workFolder();
        return bridge.tools().stream()
                .map(tool -> new Offer(VsCodeToolPolicy.RUN_COMMAND.equals(tool.name()) && folder != null
                        ? commandTool(tool.definition(), folder)
                        : tool.definition(), tool.source(), null))
                .toList();
    }

    /**
     * Every tool there is, most useful first: the app's own, the command tool, VS Code's tools that
     * only read, then the rest. A name the app already uses is not taken a second time.
     */
    private List<Offer> everything() {
        List<Offer> offers = new ArrayList<>(appOffers());
        List<Offer> remote = remoteOffers().stream()
                .filter(candidate -> offers.stream().noneMatch(taken -> taken.name().equals(candidate.name())))
                .toList();
        remote.stream().filter(offer -> VsCodeToolPolicy.RUN_COMMAND.equals(offer.name())).forEach(offers::add);
        remote.stream().filter(offer -> VsCodeToolPolicy.readOnly(offer.name())).forEach(offers::add);
        remote.stream()
                .filter(offer -> !VsCodeToolPolicy.RUN_COMMAND.equals(offer.name()) && !VsCodeToolPolicy.readOnly(offer.name()))
                .forEach(offers::add);
        return offers;
    }

    /** The command tool as the model sees it: it starts in the workspace folder, not in VS Code's. */
    static ToolDefinition commandTool(ToolDefinition original, String folder) {
        return new ToolDefinition(original.name(),
                "Runs one shell command on the user's machine and returns what it printed and its exit code. Use it "
                        + "for command-line tools such as git, mvn, npm, helm, grep, ls and cat. It runs in " + folder
                        + ", the workspace folder where the repositories are, unless cwd is given. A relative cwd, "
                        + "such as a repository's folder name, is resolved against that folder. Every call starts a "
                        + "new shell: a cd or an exported variable does not carry over to the next call, so chain "
                        + "steps with && in one command. The command cannot ask for input and must end by itself: "
                        + "no watch, tail -f or editors.",
                original.inputSchema());
    }

    @Override
    public Mono<PromptAccepted> submit(PromptRequest request) {
        return Mono.defer(() -> {
            validate(request);
            Chosen agent = choose(request.agent());
            String toolset = request.toolset();
            if (toolset == null || toolset.isBlank() || toolset.equals("none")) {
                return Mono.just(start(request, agent, null, ""));
            }
            if (toolset.equals(ALL_TOOLSET)) {
                List<Offer> selected = select(everything(), request.tools(), true);
                return allInstructions(selected)
                        .map(instructions -> start(request, agent, toolbox(selected, VSCODE_TOOL_ROUNDS), instructions));
            }
            if (toolset.equals(VSCODE_TOOLSET)) {
                List<Offer> available = remoteOffers();
                if (available.isEmpty()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "VS Code offers no tools. Install Triage "
                            + "Bridge 0.0.3 or later, and check the VS Code setting triageBridge.allowTools.");
                }
                List<Offer> selected = request.tools() == null
                        ? available.stream().filter(offer -> VsCodeToolPolicy.selectedByDefault(offer.name())).toList()
                        : select(available, request.tools(), false);
                return Mono.just(start(request, agent, toolbox(selected, VSCODE_TOOL_ROUNDS), VSCODE_INSTRUCTIONS));
            }
            ToolbeltPort toolbelt = toolbelts.stream().filter(candidate -> candidate.id().equals(toolset)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown toolset: " + toolset));
            List<Offer> offers = toolbelt.tools().stream().map(tool -> new Offer(tool, SOURCE_APP, toolbelt)).toList();
            // a toolbelt that cannot describe itself must not stop the prompt from being sent
            return toolbelt.instructions().defaultIfEmpty("").onErrorReturn("")
                    .map(instructions -> start(request, agent, toolbox(offers, toolbelt.maxToolRounds()), instructions));
        });
    }

    /**
     * @param wanted  the names the person chose, or null for everything that fits
     * @param fillCap with no choice made, take the first tools up to the most a model accepts
     */
    private static List<Offer> select(List<Offer> available, List<String> wanted, boolean fillCap) {
        List<Offer> selected = wanted == null
                ? available.stream().limit(fillCap ? VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT : Long.MAX_VALUE).toList()
                : available.stream().filter(offer -> wanted.contains(offer.name())).toList();
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("Choose at least one tool that is on offer.");
        }
        if (selected.size() > VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT) {
            throw new IllegalArgumentException("Choose at most " + VsCodeToolPolicy.MAX_TOOLS_PER_PROMPT
                    + " tools. " + selected.size() + " are selected.");
        }
        return selected;
    }

    /** Guidance for a prompt that carries tools from several places: one part per place. */
    private Mono<String> allInstructions(List<Offer> selected) {
        List<ToolbeltPort> owners = selected.stream().map(Offer::owner).filter(Objects::nonNull).distinct().toList();
        boolean remote = selected.stream().anyMatch(Offer::remote);
        boolean runOc = selected.stream().anyMatch(offer -> offer.name().equals("run_oc"));
        return Flux.fromIterable(owners)
                // a toolbelt that cannot describe itself must not stop the prompt from being sent
                .concatMap(owner -> owner.instructions().defaultIfEmpty("").onErrorReturn(""))
                .filter(part -> !part.isBlank())
                .collectList()
                .map(parts -> {
                    List<String> all = new ArrayList<>();
                    all.add(ALL_HEADER);
                    all.addAll(parts);
                    if (remote) {
                        all.add("Shell commands and VS Code's own tools:\n" + vsCodeRules() + (runOc ? "\n" + PREFER_RUN_OC : ""));
                    }
                    return String.join("\n\n", all.stream().map(String::strip).toList());
                });
    }

    private void validate(PromptRequest request) {
        if (request == null || request.prompt() == null || request.prompt().isBlank()) {
            throw new IllegalArgumentException("A prompt is required.");
        }
        if (request.prompt().length() > MAX_PROMPT_CHARS) {
            throw new IllegalArgumentException("The prompt is longer than " + MAX_PROMPT_CHARS + " characters.");
        }
    }

    /**
     * The agent a prompt goes to: the one it names, or the first one listed. An agent that cannot
     * take a prompt right now is refused with its own account of why.
     */
    private Chosen choose(String wanted) {
        boolean first = wanted == null || wanted.isBlank();
        for (AgentPort port : agentPorts) {
            for (AgentInfo agent : port.agents()) {
                if (!first && !agent.id().equals(wanted)) {
                    continue;
                }
                if (!agent.available()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, agent.problem() == null
                            ? agent.label() + " is not available right now."
                            : agent.problem());
                }
                return new Chosen(port, agent);
            }
        }
        throw new IllegalArgumentException(first ? "No agent is set up." : "Unknown agent: " + wanted);
    }

    /** The tools of one run: each call goes to the toolbelt that owns the tool, or to VS Code. */
    private ActiveTools toolbox(List<Offer> selected, int maxToolRounds) {
        List<ToolDefinition> definitions = selected.stream().map(Offer::definition).toList();
        Map<String, Offer> byName = new LinkedHashMap<>();
        selected.forEach(offer -> byName.putIfAbsent(offer.name(), offer));
        return new ActiveTools() {
            @Override
            public List<ToolDefinition> definitions() {
                return definitions;
            }

            @Override
            public int maxToolRounds() {
                return maxToolRounds;
            }

            @Override
            public ToolRisk risk(String name, Map<String, Object> input) {
                Offer offer = byName.get(name);
                if (offer == null) {
                    // a tool that was not offered is refused in call(), so there is nothing to approve
                    return ToolRisk.none();
                }
                return offer.remote() ? VsCodeToolPolicy.risk(name, input) : offer.owner().risk(name, input);
            }

            @Override
            public Mono<ToolOutput> call(String name, Map<String, Object> input, ToolContext context) {
                Offer offer = byName.get(name);
                if (offer == null) {
                    return Mono.just(ToolOutput.failed("The tool " + name + " was not offered for this prompt."));
                }
                if (!offer.remote()) {
                    return offer.owner().call(name, input);
                }
                Map<String, Object> sent = VsCodeToolPolicy.RUN_COMMAND.equals(name) ? inWorkFolder(input) : input;
                return context.invokeRemote(name, sent)
                        .map(output -> new ToolOutput(OutputRedactor.redact(output.content()), output.outcome()));
            }
        };
    }

    /**
     * A command with no folder runs in the workspace folder, and a relative folder is taken from
     * there, so a repository can be named by its folder name alone.
     */
    private Map<String, Object> inWorkFolder(Map<String, Object> input) {
        String folder = workFolder.workFolder();
        if (folder == null) {
            return input;
        }
        Object given = input == null ? null : input.get("cwd");
        String cwd = given instanceof String text ? text.strip() : "";
        String resolved;
        if (cwd.isEmpty()) {
            resolved = folder;
        } else if (cwd.startsWith("~") || cwd.startsWith("/")) {
            return input;
        } else {
            try {
                resolved = Path.of(folder).resolve(cwd).normalize().toString();
            } catch (RuntimeException e) {
                return input;
            }
        }
        Map<String, Object> sent = new LinkedHashMap<>(input == null ? Map.of() : input);
        sent.put("cwd", resolved);
        return sent;
    }

    private PromptAccepted start(PromptRequest request, Chosen agent, ActiveTools tools, String instructions) {
        String id = UUID.randomUUID().toString();
        String modelId = request.modelId() == null || request.modelId().isBlank() ? null : request.modelId();
        AgentRun run = new AgentRun(id, agent.agent().id(), compose(request, instructions), modelId,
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

        Flux<PromptEvent> events = agent.port().run(run, executor)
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
            text.append(instructions.strip()).append("\n\n").append(REQUEST_MARKER).append('\n');
        }
        text.append(request.prompt().strip());
        if (request.structured()) {
            text.append("\n\n").append(StructuredAnswer.INSTRUCTION);
        }
        return text.toString();
    }

    private Flux<PromptEvent> finish(PromptEvent.Done done, boolean structured, String answer, Instant started) {
        PromptEvent.Done timed = new PromptEvent.Done(done.model(), done.toolRounds(),
                Duration.between(started, clock.instant()).toMillis(), done.session());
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
