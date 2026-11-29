package com.triage.agent.bridge.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.adapters.outbound.SessionToolbeltAdapter;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.Findings;
import com.triage.agent.bridge.domain.ImageRef;
import com.triage.agent.bridge.domain.ImageUpload;
import com.triage.agent.bridge.domain.Message;
import com.triage.agent.bridge.domain.ModelInfo;
import com.triage.agent.bridge.domain.Plan;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.SavedImage;
import com.triage.agent.bridge.domain.SavedSession;
import com.triage.agent.bridge.domain.SavedTurn;
import com.triage.agent.bridge.domain.SessionDetail;
import com.triage.agent.bridge.domain.SessionList;
import com.triage.agent.bridge.domain.SessionSummary;
import com.triage.agent.bridge.domain.StructuredAnswer;
import com.triage.agent.bridge.domain.ToolChoice;
import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.bridge.domain.Toolset;
import com.triage.agent.bridge.domain.Transcript;
import com.triage.agent.bridge.domain.VsCodeToolPolicy;
import com.triage.agent.bridge.ports.inbound.BridgeInboundPort;
import com.triage.agent.bridge.ports.outbound.AgentPort;
import com.triage.agent.bridge.ports.outbound.AgentPort.ToolContext;
import com.triage.agent.bridge.ports.outbound.AgentPort.ToolExecutor;
import com.triage.agent.bridge.ports.outbound.BridgePort;
import com.triage.agent.bridge.ports.outbound.ImageStorePort;
import com.triage.agent.bridge.ports.outbound.ScopePort;
import com.triage.agent.bridge.ports.outbound.SelectionPort;
import com.triage.agent.bridge.ports.outbound.SessionStorePort;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;
import com.triage.agent.bridge.ports.outbound.WorkFolderPort;
import com.triage.agent.shared.OutputRedactor;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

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
 *
 * <p>A prompt belongs to a session. The app keeps what was said in it (the person's messages, the
 * model's replies, every tool call and its output) and hands it to the agent with the next prompt,
 * so a follow-up is answered by a model that still knows what it read.
 *
 * <p>One prompt can take several runs of the agent. A model that stops in the middle of an
 * investigation, without a report and without a question, is told once to carry on, and once
 * more to finish; the person sees one answer.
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
    static final int KEPT_CONVERSATIONS = 30;
    /** How many sessions the list holds, newest first. Older ones stay on disk. */
    static final int LISTED_SESSIONS = 200;
    /** While a prompt is being answered, its session is written down at most this often. */
    static final Duration SAVE_EVERY = Duration.ofSeconds(5);
    /** How long a prompt waits to be told where the picked repositories run, before it goes without. */
    static final Duration SCOPE_TIMEOUT = Duration.ofSeconds(60);
    static final String INTERRUPTED_TEXT = "The app was closed before this was answered. Send it again to carry on.";
    /** The most skills one message can carry, and the most repositories or clusters one session can. */
    static final int MAX_SKILLS = 5;
    static final int MAX_PICKS = 20;
    /** Pictures one message can carry. */
    static final int MAX_IMAGES = 10;
    static final int VSCODE_TOOL_ROUNDS = 50;
    /** How often one prompt may be pushed on after the model stopped without a conclusion. */
    static final int MAX_NUDGES = 2;
    /** The most of one tool's output a model is given; the middle of anything longer is cut. */
    static final int MAX_TOOL_OUTPUT_CHARS = 30_000;
    static final int MAX_QUESTION_OPTIONS = 6;
    /** A reply after tool use that is shorter than this is a remark, not an answer. */
    static final int BARE_REPLY_CHARS = 160;
    /** A reply longer than this is taken as the answer, whatever it says it will do next. */
    static final int FULL_REPLY_CHARS = 1_500;
    /** Characters of history to send when the model's size is not known. */
    static final int DEFAULT_HISTORY_CHARS = 200_000;
    static final int MIN_HISTORY_CHARS = 40_000;
    static final int MAX_HISTORY_CHARS = 600_000;
    static final int CHOICE_DESCRIPTION_CHARS = 240;
    /** Longest silence tolerated from the agent before the run is failed. */
    static final Duration IDLE_TIMEOUT = Duration.ofMinutes(5);
    static final Duration KEEP_ALIVE_EVERY = Duration.ofMinutes(1);

    static final String DENIED_TEXT = "DENIED: the user did not approve this call, so nothing was run. Do not try the "
            + "same thing another way. Carry on without it, or say what you could not do.";
    static final String UNANSWERED_TEXT = "DENIED: the user did not answer the approval request in time, so nothing "
            + "was run. Carry on without it, or say what you could not do.";

    /** Put before the earlier messages when a session is sent to an agent as one text. */
    static final String EARLIER_HEADER = "Earlier in this session, oldest first. This is a record of what "
            + "happened, not something to answer again:";
    static final String ANSWER_PREFIX = "The user answered: ";
    static final String NO_ANSWER_TEXT = "The user did not answer in time. Say what you assumed, carry on with "
            + "that, and note it under what you could not check.";
    static final String NO_QUESTION_TEXT = "ask_user needs the question to ask. Call it again with one.";
    /** What a model replies to a nudge when its earlier reply already was the whole answer. */
    static final String DONE_WORD = "DONE";
    static final String NUDGE_TEXT = "You stopped before finishing. If there is more to check, carry on now: call "
            + "the next tool instead of describing it. If you have found the cause, call report_findings. If you "
            + "need something only the user can tell you, call ask_user. If the user only asked a simple question "
            + "and you have already answered it in full, reply with the single word " + DONE_WORD + ".";
    static final String FINISH_TEXT = "Finish now: call report_findings with what you have found so far, your "
            + "confidence, and what you could not check. If there was nothing to investigate and you have already "
            + "answered in full, reply with the single word " + DONE_WORD + ".";
    static final String SESSION_GONE = "session_not_found";

    /** Words a model uses when it announces a step instead of taking it. */
    private static final Pattern ANNOUNCES = Pattern.compile(
            "\\b(?:i['’]ll|i will|let me(?! know)|i['’]m going to|i am going to|next,? i|now i(?:['’]ll| will| need)"
                    + "|i (?:need|want) to (?:check|look|see|inspect|read|examine|investigate|find|run|verify))\\b",
            Pattern.CASE_INSENSITIVE);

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
            - Some of VS Code's tools only work inside VS Code's own chat. If one fails that way, do not try \
            it again: change a file with edit_file or write_file when they are listed, and run a command with \
            triage_run_command.
            - Say what you ran, and quote the lines your conclusion rests on.""";
    }

    /** What a model is told to use when a tool of VS Code's cannot work from here. */
    static final String INSTEAD = "To change a file use edit_file or write_file, to read one use read_file, and to "
            + "run a command use triage_run_command.";

    /**
     * VS Code tools that answered that they need VS Code's chat view. They are not offered again
     * while the app runs: a model that is offered one tries it first and loses a step each time.
     */
    private final Set<String> unusable = ConcurrentHashMap.newKeySet();

    private final List<AgentPort> agentPorts;
    private final BridgePort bridge;
    private final List<ToolbeltPort> toolbelts;
    private final List<SelectionPort> selections;
    private final ScopePort scope;
    private final WorkFolderPort workFolder;
    private final ImageStorePort imageStore;
    private final SessionStorePort store;
    private final Clock clock;
    /** One thread writes sessions down, so what is written for a session is written in order. */
    Scheduler saver = Schedulers.newSingle("session-store", true);
    /** While a prompt is being answered, its session is written down at most this often. */
    Duration saveEvery = SAVE_EVERY;
    /** How long a tool call waits for the person before it counts as denied. */
    Duration approvalTimeout = Duration.ofMinutes(30);

    /** Recent runs, oldest evicted first. Each stream replays from the start for late subscribers. */
    private final Map<String, Run> runs = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Run> eldest) {
            return size() > KEPT_RUNS;
        }
    });

    /**
     * The sessions in memory, the one used longest ago dropped first. A dropped one is read back
     * from the store when it is needed again; one that is answering is never dropped.
     */
    private final Map<String, Conversation> conversations = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Conversation> eldest) {
            return size() > KEPT_CONVERSATIONS && eldest.getValue().activeTurn == null;
        }
    });

    private enum Verdict {
        APPROVED, DENIED, TIMED_OUT, CANCELLED
    }

    private record Run(Flux<PromptEvent> events, Sinks.Empty<Void> cancel, AtomicBoolean cancelled,
            Map<String, Sinks.One<Verdict>> approvals, Map<String, Sinks.One<String>> questions) {
    }

    /** Everything said in one session. Guarded by its own monitor. */
    private static final class Conversation {
        final String id;
        final Transcript transcript;
        /** The prompt that is being answered now, or null. One at a time. */
        volatile String activeTurn;
        /** The agent that answered last, and its own id for the conversation when it keeps one. */
        String sessionAgent;
        String agentSession;
        /** What the person picked for the session in the prompt box. */
        List<String> repos = List.of();
        List<String> clusters = List.of();
        String title = "";
        final Instant created;
        Instant updated;
        /** What the page has been shown, prompt by prompt, oldest first. */
        final List<Shown> turns = new ArrayList<>();
        /** When it was last handed to the store, on the clock that only counts ({@link System#nanoTime()}). */
        long savedAt;

        Conversation(String id, Instant now) {
            this.id = id;
            this.transcript = new Transcript();
            this.created = now;
            this.updated = now;
        }

        /** A session read back from the store. A prompt the app went away on is closed here. */
        Conversation(SavedSession kept) {
            SessionSummary summary = kept.summary();
            this.id = summary.id();
            this.transcript = new Transcript(kept.transcript());
            this.sessionAgent = kept.sessionAgent();
            this.agentSession = kept.agentSession();
            this.repos = summary.repos();
            this.clusters = summary.clusters();
            this.title = summary.title() == null ? "" : summary.title();
            this.created = summary.created() == null ? Instant.EPOCH : summary.created();
            this.updated = summary.updated() == null ? this.created : summary.updated();
            for (SavedTurn turn : kept.turns()) {
                Shown shown = new Shown(turn.withoutEvents());
                shown.events.addAll(turn.events());
                shown.times.addAll(turn.times());
                if (!turn.ended()) {
                    shown.events.add(new PromptEvent.Error(SavedTurn.INTERRUPTED_CODE, INTERRUPTED_TEXT));
                    if (!shown.times.isEmpty()) {
                        // nobody knows when the app went away: the last thing it wrote down is the closest
                        shown.times.add(shown.times.get(shown.times.size() - 1));
                    }
                }
                turns.add(shown);
            }
        }
    }

    /** One prompt as the page sees it: what was asked, and every event shown for it so far. */
    private static final class Shown {
        final SavedTurn asked;
        final List<PromptEvent> events = new ArrayList<>();
        /** When each of them happened, in the same order. Empty when the session was kept without times. */
        final List<Long> times = new ArrayList<>();

        Shown(SavedTurn asked) {
            this.asked = asked;
        }

        SavedTurn kept() {
            return asked.withEvents(events, times);
        }
    }

    /**
     * What a prompt's picks come to.
     *
     * @param session what the model is told about the session's repositories and clusters, or blank
     * @param skills  the skills attached to this message, written out, or blank
     */
    private record Picked(List<String> repos, List<String> clusters, String session, String skills) {

        /** The toolbelts' guidance with the session's picks after it. */
        String after(String instructions) {
            if (session.isBlank()) {
                return instructions;
            }
            return instructions == null || instructions.isBlank() ? session : instructions.strip() + "\n\n" + session;
        }

        /** What the person typed, with the skills they attached in front of it. */
        String before(String prompt) {
            return skills.isBlank() ? prompt : skills + "\n\n" + prompt;
        }
    }

    /** One prompt from the person and the runs of the agent it takes to answer it. */
    private static final class Turn {
        final String id;
        final PromptRequest request;
        final Chosen agent;
        /** Null when the prompt carries no tools. */
        final ActiveTools tools;
        final String instructions;
        final Conversation conversation;
        final Instant started;
        /** What the page is shown for this prompt, kept with the session. */
        final Shown shown;
        /** The pictures the person attached to this prompt. */
        final List<ImageRef> images;
        final Map<String, Sinks.One<Verdict>> approvals = new ConcurrentHashMap<>();
        final Map<String, Sinks.One<String>> questions = new ConcurrentHashMap<>();
        /** Everything the model wrote, for the structured answer. */
        final StringBuilder answer = new StringBuilder();
        /** What the model wrote since the last tool result: how its reply ends. */
        final StringBuilder ending = new StringBuilder();
        final AtomicBoolean reported = new AtomicBoolean();
        final AtomicBoolean released = new AtomicBoolean();
        int runs;
        int nudges;
        int toolCalls;
        int toolCallsThisRun;
        int toolRounds;
        /** The agent's own conversation id, as its last run reported it. */
        String session;
        /** The agent no longer had its conversation, so it is sent ours instead. */
        boolean sessionLost;

        Turn(String id, PromptRequest request, Chosen agent, ActiveTools tools, String instructions,
                Conversation conversation, Instant started, Shown shown, List<ImageRef> images) {
            this.id = id;
            this.shown = shown;
            this.images = images;
            this.request = request;
            this.agent = agent;
            this.tools = tools;
            this.instructions = instructions == null ? "" : instructions;
            this.conversation = conversation;
            this.started = started;
        }
    }

    /**
     * The model's reply to a nudge, kept back until it is clear that it is more than the word
     * {@link #DONE_WORD}: a reply that is only that word is never shown.
     */
    private static final class Held {
        final String reason;
        /** Where the transcript stood before the nudge, to take the nudge back out of it. */
        final int mark;
        final StringBuilder text = new StringBuilder();
        boolean let;

        Held(String reason, int mark) {
            this.reason = reason;
            this.mark = mark;
        }
    }

    /** The tools of one run, wherever they execute. */
    private interface ActiveTools {

        List<ToolDefinition> definitions();

        int maxToolRounds();

        ToolRisk risk(String name, Map<String, Object> input);

        /** Whether the tool is on offer and this app runs it, rather than VS Code. */
        boolean runsHere(String name);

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
        this(agentPorts, bridge, toolbelts, List.of(), workFolder, clock);
    }

    public BridgeUseCase(List<AgentPort> agentPorts, BridgePort bridge, List<ToolbeltPort> toolbelts,
            List<SelectionPort> selections, WorkFolderPort workFolder, Clock clock) {
        this(agentPorts, bridge, toolbelts, selections, workFolder, SessionStorePort.NONE, clock);
    }

    public BridgeUseCase(List<AgentPort> agentPorts, BridgePort bridge, List<ToolbeltPort> toolbelts,
            List<SelectionPort> selections, WorkFolderPort workFolder, SessionStorePort store, Clock clock) {
        this(agentPorts, bridge, toolbelts, selections, workFolder, store, ImageStorePort.NONE, clock);
    }

    public BridgeUseCase(List<AgentPort> agentPorts, BridgePort bridge, List<ToolbeltPort> toolbelts,
            List<SelectionPort> selections, WorkFolderPort workFolder, SessionStorePort store,
            ImageStorePort imageStore, Clock clock) {
        this(agentPorts, bridge, toolbelts, selections, ScopePort.NONE, workFolder, store, imageStore, clock);
    }

    @Autowired
    public BridgeUseCase(List<AgentPort> agentPorts, BridgePort bridge, List<ToolbeltPort> toolbelts,
            List<SelectionPort> selections, ScopePort scope, WorkFolderPort workFolder, SessionStorePort store,
            ImageStorePort imageStore, Clock clock) {
        this.scope = scope == null ? ScopePort.NONE : scope;
        this.agentPorts = List.copyOf(agentPorts);
        this.bridge = bridge;
        this.toolbelts = List.copyOf(toolbelts);
        this.selections = List.copyOf(selections);
        this.workFolder = workFolder;
        this.store = store;
        this.imageStore = imageStore;
        this.clock = clock;
    }

    /** Lets what is still being written down reach the disk before the app goes away. */
    @PreDestroy
    void close() {
        saver.disposeGracefully().onErrorComplete().block(Duration.ofSeconds(5));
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
                // tools written for VS Code's chat view fail or ask in VS Code when called from here
                .filter(tool -> !VsCodeToolPolicy.chatOnly(tool.name()) && !unusable.contains(tool.name()))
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
            return recall(request.conversation()).flatMap(known -> {
                Chosen agent = choose(request.agent());
                return picked(request, known.orElse(null))
                        // the pictures are files before the model is told about them
                        .flatMap(picked -> imageStore.save(uploads(request))
                                .flatMap(saved -> accept(request, agent, picked, saved)));
            });
        });
    }

    private static List<ImageUpload> uploads(PromptRequest request) {
        return request.images() == null ? List.of() : request.images().stream().filter(Objects::nonNull).toList();
    }

    /**
     * What the model is told about the pictures of a message, after what the person typed. The
     * paths are what both sides call them by from then on.
     */
    static String imagesNote(List<SavedImage> images) {
        if (images.isEmpty()) {
            return "";
        }
        StringBuilder note = new StringBuilder("\n\n[Attached pictures]\nThe person attached ")
                .append(images.size() == 1 ? "a picture" : images.size() + " pictures")
                .append(" to this message. ").append(images.size() == 1 ? "It is" : "They are")
                .append(" saved in the triage folder:\n");
        for (SavedImage image : images) {
            note.append("- ").append(image.path()).append('\n');
        }
        return note.append("You are shown ").append(images.size() == 1 ? "it" : "them")
                .append(" with this message when your model takes pictures. If you cannot see ")
                .append(images.size() == 1 ? "it" : "them")
                .append(", say so plainly and do not guess what ")
                .append(images.size() == 1 ? "it shows" : "they show").append('.').toString();
    }

    /** The session a prompt names, read back from the store off the request's thread when it has to be. */
    private Mono<Optional<Conversation>> recall(String id) {
        if (id == null || id.isBlank()) {
            return Mono.just(Optional.empty());
        }
        Conversation inMemory = conversations.get(id);
        if (inMemory != null) {
            return Mono.just(Optional.of(inMemory));
        }
        return Mono.fromCallable(() -> Optional.of(existing(id))).subscribeOn(Schedulers.boundedElastic());
    }

    private Mono<PromptAccepted> accept(PromptRequest request, Chosen agent, Picked picked, List<SavedImage> images) {
        String toolset = request.toolset();
        if (toolset == null || toolset.isBlank() || toolset.equals("none")) {
            return Mono.just(start(request, agent, null, "", picked, images));
        }
        if (toolset.equals(ALL_TOOLSET)) {
            List<Offer> selected = select(everything(), request.tools(), true);
            return allInstructions(selected)
                    .map(instructions -> start(request, agent, toolbox(selected, VSCODE_TOOL_ROUNDS), instructions, picked, images));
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
            return Mono.just(start(request, agent, toolbox(selected, VSCODE_TOOL_ROUNDS), VSCODE_INSTRUCTIONS, picked, images));
        }
        ToolbeltPort toolbelt = toolbelts.stream().filter(candidate -> candidate.id().equals(toolset)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown toolset: " + toolset));
        List<Offer> offers = toolbelt.tools().stream().map(tool -> new Offer(tool, SOURCE_APP, toolbelt)).toList();
        // a toolbelt that cannot describe itself must not stop the prompt from being sent
        return toolbelt.instructions().defaultIfEmpty("").onErrorReturn("")
                .map(instructions -> start(request, agent, toolbox(offers, toolbelt.maxToolRounds()), instructions, picked, images));
    }

    /**
     * The repositories and clusters of the prompt's session and the skills of this message, as the
     * model is told about them. Repositories and clusters stay with a session: a message that
     * names none keeps what the session has.
     */
    private Mono<Picked> picked(PromptRequest request, Conversation known) {
        List<String> repos;
        List<String> clusters;
        if (known == null) {
            repos = picks(request.repos());
            clusters = picks(request.clusters());
        } else {
            synchronized (known) {
                repos = request.repos() == null ? known.repos : picks(request.repos());
                clusters = request.clusters() == null ? known.clusters : picks(request.clusters());
            }
        }
        List<String> skills = picks(request.skills());
        if (skills.size() > MAX_SKILLS) {
            throw new IllegalArgumentException("Attach at most " + MAX_SKILLS + " skills to one message.");
        }
        if (repos.size() > MAX_PICKS || clusters.size() > MAX_PICKS) {
            throw new IllegalArgumentException("Pick at most " + MAX_PICKS + " repositories and " + MAX_PICKS
                    + " clusters for one session.");
        }
        return Mono.zip(described(SelectionPort.REPOS, repos), described(SelectionPort.CLUSTERS, clusters),
                        scoped(repos, clusters), described(SelectionPort.SKILLS, skills))
                .map(parts -> new Picked(repos, clusters,
                        String.join("\n\n", Stream.of(parts.getT1(), parts.getT2(), parts.getT3())
                                .filter(part -> !part.isBlank()).toList()),
                        parts.getT4()));
    }

    private static List<String> picks(List<String> ids) {
        return ids == null ? List.of()
                : ids.stream().filter(Objects::nonNull).map(String::strip).filter(id -> !id.isEmpty()).distinct().toList();
    }

    /**
     * Where the picked repositories run on the picked clusters. Never stops a prompt: without it the
     * model is still told the repositories and clusters.
     */
    private Mono<String> scoped(List<String> repos, List<String> clusters) {
        if (repos.isEmpty() || clusters.isEmpty()) {
            return Mono.just("");
        }
        return Mono.defer(() -> scope.describe(repos, clusters))
                .timeout(SCOPE_TIMEOUT)
                .map(String::strip)
                .defaultIfEmpty("")
                .onErrorResume(error -> {
                    log.warn("could not tell where the picked repos run: {}", error.toString());
                    return Mono.just("");
                });
    }

    private Mono<String> described(String kind, List<String> picks) {
        if (picks.isEmpty()) {
            return Mono.just("");
        }
        SelectionPort port = selections.stream().filter(candidate -> candidate.kind().equals(kind)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("This app cannot take " + kind + " with a prompt."));
        Mono<String> described = port.describe(picks).map(String::strip).defaultIfEmpty("");
        if (kind.equals(SelectionPort.SKILLS)) {
            // a skill is its text: there is nothing to fall back on
            return described;
        }
        // git or oc not answering must not stop the prompt: the model is at least told the names
        return described.onErrorResume(error -> !(error instanceof IllegalArgumentException), error -> {
            log.warn("could not describe the picked {}: {}", kind, error.toString());
            return Mono.just("The user picked these " + kind + " for this session: " + String.join(", ", picks) + ".");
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
        if (uploads(request).size() > MAX_IMAGES) {
            throw new IllegalArgumentException("Attach at most " + MAX_IMAGES + " pictures to one message.");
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
            public boolean runsHere(String name) {
                Offer offer = byName.get(name);
                return offer != null && !offer.remote();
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
                        .map(output -> {
                            if (ToolOutput.FAILED.equals(output.outcome()) && !VsCodeToolPolicy.RUN_COMMAND.equals(name)
                                    && VsCodeToolPolicy.failedForWantOfChat(name, output.content())) {
                                // it cannot work from here: say so plainly, and do not offer it again
                                if (unusable.add(name)) {
                                    log.info("tool {} only works in VS Code's chat view; it is no longer offered", name);
                                }
                                return ToolOutput.failed(name + " only works inside VS Code's own chat view, so it "
                                        + "cannot be used from here and will not be offered again. " + INSTEAD);
                            }
                            return new ToolOutput(OutputRedactor.redact(output.content()), output.outcome());
                        });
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

    /** The session a prompt names, or null for a prompt that starts one. */
    private Conversation existing(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        Conversation conversation = conversations.get(id);
        if (conversation != null) {
            return conversation;
        }
        Conversation kept = store.load(id).map(Conversation::new).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND, "This session is no longer kept, so it cannot be carried on. Start a new one."));
        // two requests may have read it at the same moment: the one that got there first stays
        Conversation first = conversations.putIfAbsent(id, kept);
        return first != null ? first : kept;
    }

    /** The prompt's session, with this prompt as the one being answered in it. */
    private Conversation claim(String conversationId, String turnId) {
        Conversation conversation = existing(conversationId);
        if (conversation == null) {
            conversation = new Conversation(UUID.randomUUID().toString(), clock.instant());
            conversations.put(conversation.id, conversation);
        }
        synchronized (conversation) {
            if (conversation.activeTurn != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "This session is still answering. Wait for it to finish, or stop it first.");
            }
            conversation.activeTurn = turnId;
        }
        return conversation;
    }

    private PromptAccepted start(PromptRequest request, Chosen agent, ActiveTools tools, String instructions,
            Picked picked, List<SavedImage> images) {
        String id = UUID.randomUUID().toString();
        Conversation conversation = claim(request.conversation(), id);
        Instant started = clock.instant();
        Shown shown = new Shown(new SavedTurn(id, request.prompt().strip(), picks(request.skills()), images,
                agent.agent().id(), agent.agent().label(), request.modelId(), request.structured(), request.autoRun(),
                bridge.status().testMode(), started, List.of(), List.of()));
        synchronized (conversation) {
            if (!agent.agent().id().equals(conversation.sessionAgent)) {
                // another agent takes over: whatever this turn adds, the first one's own conversation will not have it
                conversation.agentSession = null;
            }
            conversation.repos = picked.repos();
            conversation.clusters = picked.clusters();
            if (conversation.turns.isEmpty()) {
                conversation.title = SessionSummary.titleOf(request.prompt());
            }
            conversation.turns.add(shown);
            conversation.updated = started;
        }
        Turn turn = new Turn(id, request, agent, tools, picked.after(instructions), conversation, started, shown,
                images.stream().map(imageStore::locate).toList());
        Sinks.Empty<Void> cancel = Sinks.empty();
        AtomicBoolean cancelled = new AtomicBoolean();

        Flux<PromptEvent> events = run(turn, picked.before(request.prompt().strip()) + imagesNote(images), null)
                .onErrorResume(error -> Flux.just(toError(error)))
                .takeUntil(PromptEvent::isTerminal)
                .takeUntilOther(cancel.asMono())
                .concatWith(Flux.defer(() -> cancelled.get()
                        ? Flux.just(new PromptEvent.Error("cancelled", "The request was cancelled."))
                        : Flux.empty()))
                // the session is free again before the person can know the answer is complete
                .doOnNext(event -> {
                    show(turn, event);
                    if (PromptEvent.isTerminal(event)) {
                        release(turn);
                    }
                })
                .doFinally(signal -> release(turn))
                .replay()
                .autoConnect(0);

        runs.put(id, new Run(events, cancel, cancelled, turn.approvals, turn.questions));
        // the prompt is on disk before its answer is: an app that goes away now still shows what was asked
        save(conversation);
        return new PromptAccepted(id, conversation.id, images);
    }

    /** Keeps what the page is shown for a prompt, so the session can be opened again later. */
    private void show(Turn turn, PromptEvent event) {
        Conversation conversation = turn.conversation;
        boolean due;
        synchronized (conversation) {
            List<PromptEvent> events = turn.shown.events;
            List<Long> times = turn.shown.times;
            // a session read back without times stays without them: half a list would say nothing
            boolean timed = times.size() == events.size();
            // the wall clock, as the page uses for what it sees happen; the app's own clock times the answer
            long now = System.currentTimeMillis();
            int last = events.size() - 1;
            if (event instanceof PromptEvent.Chunk chunk && last >= 0 && events.get(last) instanceof PromptEvent.Chunk before) {
                // a reply arrives in hundreds of pieces; kept, it is one text, timed by its last piece
                events.set(last, new PromptEvent.Chunk(before.text() + chunk.text()));
                if (timed) {
                    times.set(last, now);
                }
            } else {
                events.add(event);
                if (timed) {
                    times.add(now);
                }
            }
            // once the agent waits for the person, nothing more may happen for hours: that is written down at once
            boolean waits = event instanceof PromptEvent.Question || event instanceof PromptEvent.ApprovalRequested;
            boolean milestone = event instanceof PromptEvent.ToolResult;
            due = waits || milestone && System.nanoTime() - conversation.savedAt >= saveEvery.toNanos();
        }
        // a long investigation is written down as it goes; the end of a prompt always is, in release
        if (due) {
            save(conversation);
        }
    }

    /** Hands the session, as it stands now, to the store. Never waits for the disk. */
    private void save(Conversation conversation) {
        SavedSession snapshot;
        synchronized (conversation) {
            conversation.savedAt = System.nanoTime();
            snapshot = snapshot(conversation);
        }
        try {
            saver.schedule(() -> {
                try {
                    store.save(snapshot);
                } catch (RuntimeException e) {
                    log.warn("session {} could not be saved: {}", snapshot.summary().id(), e.toString());
                }
            });
        } catch (RuntimeException rejected) {
            log.warn("session {} was not saved: the app is closing", snapshot.summary().id());
        }
    }

    /** The caller holds the conversation's monitor. */
    private static SavedSession snapshot(Conversation conversation) {
        List<SavedTurn> turns = conversation.turns.stream().map(Shown::kept).toList();
        return new SavedSession(SavedSession.VERSION, summary(conversation, turns), conversation.sessionAgent,
                conversation.agentSession, conversation.transcript.messages(), turns);
    }

    private static SessionSummary summary(Conversation conversation, List<SavedTurn> turns) {
        SavedTurn last = turns.isEmpty() ? null : turns.get(turns.size() - 1);
        return new SessionSummary(conversation.id, conversation.title, conversation.created, conversation.updated,
                turns.size(), last == null ? SessionSummary.ANSWERED : last.state(), last == null ? null : last.agentLabel(),
                conversation.repos, conversation.clusters);
    }

    /** Ends a prompt's hold on its session. Nobody can answer its questions once it is over. */
    private void release(Turn turn) {
        if (!turn.released.compareAndSet(false, true)) {
            return;
        }
        turn.approvals.values().forEach(verdict -> verdict.tryEmitValue(Verdict.CANCELLED));
        turn.questions.values().forEach(Sinks.One::tryEmitEmpty);
        Conversation conversation = turn.conversation;
        synchronized (conversation) {
            conversation.transcript.close();
            if (turn.id.equals(conversation.activeTurn)) {
                conversation.activeTurn = null;
            }
            conversation.updated = clock.instant();
        }
        save(conversation);
    }

    /**
     * One run of the agent within a prompt: the person's message, or the app telling the model to
     * carry on. Ends with the prompt's Done or Error, or leads into the next run.
     *
     * @param say    what the model is told now
     * @param reason why it is told, when it is a nudge; null for the person's own message
     */
    private Flux<PromptEvent> run(Turn turn, String say, String reason) {
        return Flux.defer(() -> {
            Conversation conversation = turn.conversation;
            AgentRun agentRun;
            // where the session stood before this was said, to take it back out if it has to be
            int mark;
            synchronized (conversation) {
                conversation.transcript.close();
                List<Message> before = conversation.transcript.messages();
                mark = before.size();
                // the pictures go with what the person said, not with a nudge from the app
                List<ImageRef> images = reason == null ? turn.images : List.<ImageRef>of();
                conversation.transcript.user(say, images);
                agentRun = toAgentRun(turn, before, say, images);
            }
            Held held = reason == null ? null : new Held(reason, mark);
            turn.runs++;
            turn.toolCallsThisRun = 0;
            turn.ending.setLength(0);
            ToolExecutor executor = turn.tools == null
                    ? (callId, name, input, context) -> Mono.just(ToolOutput.failed("No tools were offered for this prompt."))
                    : (callId, name, input, context) -> gated(turn, callId, name, input, context);
            boolean withSession = agentRun.session() != null;
            return turn.agent.port().run(agentRun, executor)
                    .timeout(IDLE_TIMEOUT)
                    .filter(event -> !(event instanceof PromptEvent.KeepAlive))
                    .concatMap(event -> {
                        if (event instanceof PromptEvent.Done done) {
                            return afterDone(turn, done, held);
                        }
                        if (event instanceof PromptEvent.Error error) {
                            if (withSession && SESSION_GONE.equals(error.code()) && !turn.sessionLost) {
                                return withoutItsSession(turn, say, reason, mark);
                            }
                            return Flux.concat(letGo(held, null), Flux.just(error));
                        }
                        record(turn, event);
                        return held == null || held.let ? Flux.just(event) : letGo(held, event);
                    });
        });
    }

    /** Exactly what one run hands to the agent, given what was said in the session before it. */
    private AgentRun toAgentRun(Turn turn, List<Message> before, String say, List<ImageRef> withIt) {
        PromptRequest request = turn.request;
        AgentInfo agent = turn.agent.agent();
        Conversation conversation = turn.conversation;
        String id = turn.runs == 0 ? turn.id : turn.id + "-" + turn.runs;
        String modelId = request.modelId() == null || request.modelId().isBlank() ? null : request.modelId();
        List<ToolDefinition> definitions = turn.tools == null ? List.of() : turn.tools.definitions();
        int rounds = turn.tools == null ? 0 : turn.tools.maxToolRounds();
        // the answer contract goes with the person's own message, not with a nudge
        String text = request.structured() && turn.runs == 0 ? say + "\n\n" + StructuredAnswer.INSTRUCTION : say;
        List<ImageRef> images = withIt;
        List<Message> earlier = new ArrayList<>(merged(before));
        if (!earlier.isEmpty() && earlier.get(earlier.size() - 1).fromUser()) {
            // what the person said last went unanswered: it is said again, together with this
            Message unanswered = earlier.remove(earlier.size() - 1);
            text = unanswered.text() + "\n\n" + text;
            images = Stream.concat(unanswered.images().stream(), withIt.stream()).distinct().toList();
        }

        if (earlier.isEmpty()) {
            return new AgentRun(id, agent.id(), withInstructions(turn.instructions, text), modelId, definitions, rounds)
                    .withImages(images);
        }
        String session = turn.sessionLost ? null
                : turn.session != null ? turn.session
                : agent.id().equals(conversation.sessionAgent) ? conversation.agentSession : null;
        if (session != null) {
            // the agent has the conversation itself: it only needs what is new
            return new AgentRun(id, agent.id(), text, modelId, definitions, rounds, List.of(), session, images);
        }
        int budget = historyBudget(agent, modelId);
        if (agent.history()) {
            earlier.set(0, Message.user(withInstructions(turn.instructions, earlier.get(0).text()), earlier.get(0).images()));
            return new AgentRun(id, agent.id(), text, modelId, definitions, rounds, Transcript.fit(earlier, budget), null,
                    images);
        }
        // an agent that takes one text and keeps nothing: the session so far is written into it
        StringBuilder prompt = new StringBuilder();
        if (!turn.instructions.isBlank()) {
            prompt.append(turn.instructions.strip()).append("\n\n");
        }
        prompt.append(EARLIER_HEADER).append("\n\n")
                .append(Transcript.flatten(Transcript.fit(earlier, budget)))
                .append("\n\n").append(REQUEST_MARKER).append('\n').append(text);
        return new AgentRun(id, agent.id(), prompt.toString(), modelId, definitions, rounds).withImages(images);
    }

    /** Two messages from the person in a row (the first went unanswered) become one, as models expect turns. */
    private static List<Message> merged(List<Message> messages) {
        List<Message> merged = new ArrayList<>();
        for (Message message : messages) {
            Message last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (last != null && last.fromUser() && message.fromUser()) {
                merged.set(merged.size() - 1, Message.user(last.text() + "\n\n" + message.text(),
                        Stream.concat(last.images().stream(), message.images().stream()).distinct().toList()));
            } else {
                merged.add(message);
            }
        }
        return merged;
    }

    /** About half of what the model can read, in characters: the tools and the reply need room too. */
    private static int historyBudget(AgentInfo agent, String modelId) {
        int tokens = agent.models().stream()
                .filter(model -> modelId == null || model.id().equals(modelId))
                .mapToInt(ModelInfo::maxInputTokens)
                .findFirst().orElse(0);
        if (tokens <= 0) {
            return DEFAULT_HISTORY_CHARS;
        }
        return (int) Math.max(MIN_HISTORY_CHARS, Math.min(MAX_HISTORY_CHARS, tokens * 3L / 2));
    }

    /** Takes in one event of a run: what the model said goes into the session. */
    private void record(Turn turn, PromptEvent event) {
        synchronized (turn.conversation) {
            turn.conversation.transcript.accept(event);
        }
        if (event instanceof PromptEvent.Chunk chunk) {
            turn.answer.append(chunk.text());
            turn.ending.append(chunk.text());
        } else if (event instanceof PromptEvent.ToolCall) {
            turn.toolCalls++;
            turn.toolCallsThisRun++;
        } else if (event instanceof PromptEvent.ToolResult) {
            turn.ending.setLength(0);
        }
    }

    /**
     * A reply to a nudge is kept back while it could still be the word {@link #DONE_WORD}. Once it
     * is more than that, the person is told the model was pushed on, then shown the reply.
     *
     * @param event the event that just arrived, or null to let go of whatever is kept
     */
    private static Flux<PromptEvent> letGo(Held held, PromptEvent event) {
        if (held == null || held.let) {
            return event == null ? Flux.empty() : Flux.just(event);
        }
        if (event instanceof PromptEvent.Chunk chunk) {
            held.text.append(chunk.text());
            if (couldBeDone(held.text)) {
                return Flux.empty();
            }
        } else if (event == null && held.text.isEmpty()) {
            return Flux.empty();
        }
        held.let = true;
        List<PromptEvent> out = new ArrayList<>();
        out.add(new PromptEvent.Nudged(held.reason));
        if (!held.text.isEmpty()) {
            out.add(new PromptEvent.Chunk(held.text.toString()));
        }
        if (event != null && !(event instanceof PromptEvent.Chunk)) {
            out.add(event);
        }
        return Flux.fromIterable(out);
    }

    /** Whether the text so far is the word DONE, or the start of it, give or take quotes and a full stop. */
    static boolean couldBeDone(CharSequence text) {
        String said = text.toString().strip().replaceAll("^[\"'`*]+", "").replaceAll("[\"'`*.!]+$", "");
        return said.length() <= DONE_WORD.length() && DONE_WORD.regionMatches(true, 0, said, 0, said.length());
    }

    private Flux<PromptEvent> afterDone(Turn turn, PromptEvent.Done done, Held held) {
        Conversation conversation = turn.conversation;
        turn.toolRounds += done.toolRounds();
        if (done.session() != null) {
            turn.session = done.session();
        }
        synchronized (conversation) {
            conversation.transcript.close();
            if (held != null && !held.let) {
                // the reply to the nudge was the word, or nothing: what came before it was the answer
                conversation.transcript.rewind(held.mark);
            }
        }
        if (held != null && !held.let) {
            return finish(turn, done);
        }
        String reason = stoppedWithoutAConclusion(turn);
        if (reason != null) {
            turn.nudges++;
            log.info("model stopped without a conclusion prompt={} reason={} nudge={}", turn.id, reason, turn.nudges);
            return run(turn, turn.nudges == 1 ? NUDGE_TEXT : FINISH_TEXT, reason);
        }
        return finish(turn, done);
    }

    /**
     * Why the run that just ended is not an answer yet, or null when it is one. A model that used
     * tools and then stopped on a remark, or that says what it will do next and does not do it, has
     * stopped in the middle. A report, a long written answer, or a reply that used no tools and
     * announces nothing is an answer.
     */
    private static String stoppedWithoutAConclusion(Turn turn) {
        if (turn.tools == null || turn.request.structured() || turn.nudges >= MAX_NUDGES || turn.reported.get()
                || !turn.tools.runsHere(SessionToolbeltAdapter.REPORT_FINDINGS)) {
            return null;
        }
        String ending = turn.ending.toString().strip();
        if (ending.length() > FULL_REPLY_CHARS) {
            return null;
        }
        String tail = ending.substring(Math.max(0, ending.length() - 400));
        boolean announces = tail.endsWith(":") || ANNOUNCES.matcher(tail).find();
        if (turn.nudges > 0) {
            // pushed on once already: only a model that went back to work and stalled again is pushed to finish
            return turn.toolCallsThisRun > 0 && (announces || ending.length() < BARE_REPLY_CHARS)
                    ? PromptEvent.Nudged.NO_REPORT : null;
        }
        if (turn.toolCalls == 0) {
            return announces ? PromptEvent.Nudged.STOPPED_EARLY : null;
        }
        return announces || ending.length() < BARE_REPLY_CHARS ? PromptEvent.Nudged.STOPPED_EARLY : null;
    }

    /** The agent no longer has its own conversation: say the same again, with ours written out. */
    private Flux<PromptEvent> withoutItsSession(Turn turn, String say, String reason, int mark) {
        Conversation conversation = turn.conversation;
        log.info("agent lost its conversation, sending ours prompt={} agent={}", turn.id, turn.agent.agent().id());
        turn.sessionLost = true;
        turn.session = null;
        synchronized (conversation) {
            conversation.agentSession = null;
            // what was just said is said again by the next run
            conversation.transcript.rewind(mark);
        }
        return run(turn, say, reason);
    }

    /** Runs the call, after the person's approval when its risk asks for one. */
    private Mono<ToolOutput> gated(Turn turn, String callId, String name, Map<String, Object> input, ToolContext context) {
        ActiveTools tools = turn.tools;
        boolean autoRun = turn.request.autoRun();
        String runId = turn.id;
        ToolRisk risk = tools.risk(name, input);
        Mono<ToolOutput> work;
        if (SessionToolbeltAdapter.ASK_USER.equals(name) && tools.runsHere(name)) {
            work = ask(turn, callId, input, context);
        } else if (!risk.needsApproval()) {
            work = tools.call(name, input, context);
        } else if (autoRun && ToolRisk.ASK.equals(risk.level())) {
            log.info("tool approved by auto-run run={} tool={} input={}", runId, name, brief(input));
            context.emit(new PromptEvent.ApprovalResolved(callId, true, PromptEvent.ApprovalResolved.BY_AUTO_RUN));
            work = tools.call(name, input, context);
        } else {
            Sinks.One<Verdict> verdict = Sinks.one();
            turn.approvals.put(callId, verdict);
            log.info("tool waits for approval run={} tool={} level={} input={}", runId, name, risk.level(), brief(input));
            context.emit(new PromptEvent.ApprovalRequested(callId, risk.level(), risk.reason()));
            work = verdict.asMono()
                    .timeout(approvalTimeout, Mono.just(Verdict.TIMED_OUT))
                    .doFinally(signal -> turn.approvals.remove(callId, verdict))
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
        if (SessionToolbeltAdapter.REPORT_FINDINGS.equals(name) && tools.runsHere(name)) {
            work = work.doOnNext(output -> report(turn, callId, input, output, context));
        } else if (SessionToolbeltAdapter.UPDATE_PLAN.equals(name) && tools.runsHere(name)) {
            work = work.doOnNext(output -> plan(turn, callId, input, output, context));
        }
        Mono<ToolOutput> capped = work.map(BridgeUseCase::capped);
        // a long command, or a person who takes a while to answer, must not look like a hung agent
        return Mono.using(
                () -> Flux.interval(KEEP_ALIVE_EVERY).subscribe(tick -> context.emit(new PromptEvent.KeepAlive())),
                ticker -> capped,
                Disposable::dispose);
    }

    /** Puts the model's question in front of the person and waits for what they say. */
    private Mono<ToolOutput> ask(Turn turn, String callId, Map<String, Object> input, ToolContext context) {
        String question = text(input == null ? null : input.get("question"));
        if (question.isEmpty()) {
            return Mono.just(ToolOutput.failed(NO_QUESTION_TEXT));
        }
        List<String> options = new ArrayList<>();
        if (input.get("options") instanceof List<?> offered) {
            offered.stream().map(BridgeUseCase::text).filter(option -> !option.isEmpty()).distinct()
                    .limit(MAX_QUESTION_OPTIONS).forEach(options::add);
        }
        String why = text(input.get("why"));
        Sinks.One<String> answer = Sinks.one();
        turn.questions.put(callId, answer);
        log.info("model asks the user prompt={} call={}", turn.id, callId);
        context.emit(new PromptEvent.Question(callId, question, options, why.isEmpty() ? null : why));
        return answer.asMono()
                .map(said -> {
                    context.emit(new PromptEvent.Answered(callId, said, PromptEvent.Answered.BY_PERSON));
                    return ToolOutput.ok(ANSWER_PREFIX + said);
                })
                .timeout(approvalTimeout, Mono.fromSupplier(() -> {
                    context.emit(new PromptEvent.Answered(callId, null, PromptEvent.Answered.BY_TIMEOUT));
                    return ToolOutput.failed(NO_ANSWER_TEXT);
                }))
                .doFinally(signal -> turn.questions.remove(callId, answer));
    }

    /** Shows the person the plan the model just sent, in place of the one before, when the toolbelt accepted it. */
    private void plan(Turn turn, String callId, Map<String, Object> input, ToolOutput output, ToolContext context) {
        if (!ToolOutput.OK.equals(output.outcome())) {
            return;
        }
        try {
            context.emit(new PromptEvent.Planned(callId, Plan.from(input)));
        } catch (IllegalArgumentException e) {
            // the toolbelt accepted what this cannot read: the work goes on, only the checklist is missing
            log.warn("a plan could not be read prompt={}: {}", turn.id, e.getMessage());
        }
    }

    /** Shows the person the report the model just handed in, when the toolbelt accepted it. */
    private void report(Turn turn, String callId, Map<String, Object> input, ToolOutput output, ToolContext context) {
        if (!ToolOutput.OK.equals(output.outcome())) {
            return;
        }
        try {
            context.emit(new PromptEvent.Reported(callId, Findings.from(input)));
            turn.reported.set(true);
        } catch (IllegalArgumentException e) {
            // the toolbelt accepted what this cannot read: the model's closing words still reach the person
            log.warn("a report could not be read prompt={}: {}", turn.id, e.getMessage());
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    /** A very long output keeps its start and its end: the start says what it is, the end is the newest. */
    static ToolOutput capped(ToolOutput output) {
        String content = output.content();
        if (content == null || content.length() <= MAX_TOOL_OUTPUT_CHARS) {
            return output;
        }
        int head = MAX_TOOL_OUTPUT_CHARS * 2 / 3;
        int tail = MAX_TOOL_OUTPUT_CHARS - head;
        return new ToolOutput(content.substring(0, head)
                + "\n[… " + (content.length() - MAX_TOOL_OUTPUT_CHARS) + " characters were cut here to save space. "
                + "Narrow the command (grep, head, tail, a line range) to see them.]\n"
                + content.substring(content.length() - tail), output.outcome());
    }

    @Override
    public Mono<SessionList> sessions() {
        return Mono.fromCallable(() -> {
            Map<String, SessionSummary> all = new LinkedHashMap<>();
            for (SessionSummary kept : store.list()) {
                all.put(kept.id(), settled(kept));
            }
            // what is in memory is newer than what is on disk, and knows whether it is answering
            List<Conversation> inMemory;
            synchronized (conversations) {
                inMemory = new ArrayList<>(conversations.values());
            }
            for (Conversation conversation : inMemory) {
                synchronized (conversation) {
                    if (!conversation.turns.isEmpty()) {
                        all.put(conversation.id, summary(conversation, conversation.turns.stream().map(Shown::kept).toList()));
                    }
                }
            }
            List<SessionSummary> newestFirst = all.values().stream()
                    .sorted(Comparator.comparing(SessionSummary::updated, Comparator.nullsFirst(Comparator.naturalOrder())).reversed())
                    .limit(LISTED_SESSIONS).toList();
            return new SessionList(newestFirst, store.place());
        }).subscribeOn(Schedulers.boundedElastic());
    }

    /** A session that is not in memory is not answering, whatever was written down last. */
    private static SessionSummary settled(SessionSummary kept) {
        boolean open = SessionSummary.WORKING.equals(kept.state()) || SessionSummary.WAITING.equals(kept.state());
        return !open ? kept : new SessionSummary(kept.id(), kept.title(), kept.created(), kept.updated(), kept.messages(),
                SessionSummary.INTERRUPTED, kept.agent(), kept.repos(), kept.clusters());
    }

    @Override
    public Mono<SessionDetail> session(String id) {
        return Mono.fromCallable(() -> {
            Conversation conversation = existing(id);
            if (conversation == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown session.");
            }
            synchronized (conversation) {
                String active = conversation.activeTurn;
                List<SavedTurn> whole = conversation.turns.stream().map(Shown::kept).toList();
                // the events of the prompt being answered are followed live, from the start, not copied here
                List<SavedTurn> turns = whole.stream().map(turn -> turn.id().equals(active) ? turn.withoutEvents() : turn)
                        .toList();
                return new SessionDetail(summary(conversation, whole), turns, active);
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }

    @Override
    public Mono<Void> forget(String id) {
        return Mono.defer(() -> {
            Conversation conversation = id == null ? null : conversations.get(id);
            if (conversation != null) {
                synchronized (conversation) {
                    if (conversation.activeTurn != null) {
                        return Mono.error(new ResponseStatusException(HttpStatus.CONFLICT,
                                "This session is still answering. Stop it first."));
                    }
                }
                conversations.remove(id);
            }
            boolean known = conversation != null;
            // on the thread that saves, so a save that was already on its way cannot bring the file back
            return Mono.fromCallable(() -> store.delete(id)).subscribeOn(saver).flatMap(deleted -> known || deleted
                    ? Mono.<Void>empty()
                    : Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown session.")));
        });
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

    @Override
    public Mono<Void> answer(String id, String callId, String answer) {
        return Mono.fromRunnable(() -> {
            String said = text(answer);
            if (said.isEmpty()) {
                throw new IllegalArgumentException("An answer is required.");
            }
            if (said.length() > MAX_PROMPT_CHARS) {
                throw new IllegalArgumentException("The answer is longer than " + MAX_PROMPT_CHARS + " characters.");
            }
            Run run = runs.get(id);
            Sinks.One<String> question = run == null ? null : run.questions().remove(callId);
            if (question == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "No question is waiting for an answer here. It may have been answered already.");
            }
            question.tryEmitValue(said);
        });
    }

    /** The exact text of a session's first message: tool guidance, the person's prompt, then the answer contract. */
    static String compose(PromptRequest request, String instructions) {
        String text = request.prompt().strip();
        return withInstructions(instructions, request.structured() ? text + "\n\n" + StructuredAnswer.INSTRUCTION : text);
    }

    /** Guidance first, then the marker, then what the person said. Without guidance, only what they said. */
    static String withInstructions(String instructions, String text) {
        if (instructions == null || instructions.isBlank()) {
            return text;
        }
        return instructions.strip() + "\n\n" + REQUEST_MARKER + '\n' + text;
    }

    /** The end of a prompt: the parsed answer when one was asked for, then one Done for all its runs. */
    private Flux<PromptEvent> finish(Turn turn, PromptEvent.Done done) {
        Conversation conversation = turn.conversation;
        synchronized (conversation) {
            // an agent that answered without a conversation of its own leaves none to go back to
            conversation.sessionAgent = turn.agent.agent().id();
            conversation.agentSession = turn.session;
        }
        PromptEvent.Done timed = new PromptEvent.Done(done.model(), turn.toolRounds,
                Duration.between(turn.started, clock.instant()).toMillis(), turn.session);
        if (!turn.request.structured()) {
            return Flux.just(timed);
        }
        try {
            StructuredAnswer parsed = StructuredAnswer.parse(turn.answer.toString());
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
