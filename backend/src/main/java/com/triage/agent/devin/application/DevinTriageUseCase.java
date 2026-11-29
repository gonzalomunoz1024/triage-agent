package com.triage.agent.devin.application;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.OcPolicy;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.deploy.domain.DeployScope;
import com.triage.agent.deploy.ports.inbound.DeployScopeInboundPort;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.Attachment;
import com.triage.agent.devin.domain.ClusterTarget;
import com.triage.agent.deploy.domain.DeployEnvironment;
import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinCheck;
import com.triage.agent.devin.domain.DevinMessage;
import com.triage.agent.devin.domain.DevinProgress;
import com.triage.agent.devin.domain.DevinSession;
import com.triage.agent.devin.domain.DevinStatus;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.EvidenceBundle;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.EvidenceRequest;
import com.triage.agent.devin.domain.EvidenceRequestParser;
import com.triage.agent.devin.domain.ImageInput;
import com.triage.agent.devin.domain.MessagePage;
import com.triage.agent.devin.domain.NewSession;
import com.triage.agent.devin.domain.Playbook;
import com.triage.agent.devin.domain.PlaybookInfo;
import com.triage.agent.devin.domain.PlaybookTemplate;
import com.triage.agent.devin.domain.ProductionGuard;
import com.triage.agent.devin.domain.RepoArchiveName;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.workspace.domain.RepoRef;
import com.triage.agent.devin.domain.SessionStage;
import com.triage.agent.devin.domain.TimelineEntry;
import com.triage.agent.devin.domain.TriageOutput;
import com.triage.agent.devin.domain.TriagePrompt;
import com.triage.agent.devin.domain.TriageStage;
import com.triage.agent.devin.ports.inbound.DevinTriageInboundPort;
import com.triage.agent.devin.ports.outbound.DevinApiPort;
import com.triage.agent.devin.ports.outbound.RepoSourcePort;
import com.triage.agent.devin.ports.outbound.TriageStorePort;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

/**
 * Runs a triage with Devin. Devin works only through its API, in its own machines, and can reach
 * only the repositories synced to its organization (and Artifactory). So this app does the parts
 * that need the user's machine and logins:
 * <ol>
 *   <li>gathers cluster evidence with the read-only oc tool and the user's own login;</li>
 *   <li>fetches each repository Devin cannot see, with the user's own git credentials, and zips it;</li>
 *   <li>uploads the evidence, archives and screenshots as session attachments, or sends the evidence
 *       as messages when the connection does not allow uploads;</li>
 *   <li>picks the user's playbook, or generates one from the repositories;</li>
 *   <li>starts the session and follows it until Devin finishes, relaying messages both ways;</li>
 *   <li>when Devin asks this Mac to run something (a read-only oc command, a search in a checkout,
 *       an HTTP call with curl), runs it after the user approves, or straight away when the switch
 *       for that kind of command is on, and sends the output back. This is the counterpart of
 *       Copilot calling the app's tools itself; {@link CommandRelay} holds the kinds of command.</li>
 * </ol>
 * Every change is saved, so a triage survives the app being closed; watching resumes on start.
 */
@Slf4j
@Service
public class DevinTriageUseCase implements DevinTriageInboundPort {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter ID_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
            .withZone(ZoneOffset.UTC);
    static final int MAX_IMAGES = 10;
    static final int MAX_IMAGE_BYTES = 10 * 1024 * 1024;
    private static final String NO_PICTURES = "This Devin does not take uploaded files, so pictures cannot go with a "
            + "message. Send the message without them.";
    /** The smallest copy of a picture that is tried; under this a screenshot can hardly be read. */
    static final long SMALLEST_PICTURE_BYTES = 64 * 1024;
    static final int MAX_MESSAGE_PAGES = 5;
    static final int FINAL_POLLS = 3;
    /** Room for command output in one follow-up message; longer output is attached in full. */
    static final int ANSWER_CHARS = 60_000;
    static final int ANSWER_CHARS_PER_COMMAND = 20_000;
    private static final Pattern SINCE = Pattern.compile("[0-9]{1,5}[smh]");
    private static final Pattern NAMESPACE = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern WORKLOAD = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/=,-]{0,252}");
    private static final Pattern CONTEXT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:/@+=-]{0,252}");

    private final DevinApiPort devin;
    private final RepoSourcePort repos;
    private final TriageStorePort store;
    private final ClusterInboundPort cluster;
    private final WorkspaceInboundPort workspace;
    private final DeployScopeInboundPort deploys;
    private final DevinProperties properties;
    private final Clock clock;
    private final EvidenceCollector collector;
    /** What this Mac can run when Devin, or the user, asks for more after the start. */
    private final CommandRelay relay;
    private final RepoPackager packager;
    private final PlaybookResolver playbooks;
    private final Pattern production;
    private final Duration partRetry;

    private final Map<String, DevinTriage> triages = new ConcurrentHashMap<>();
    private final Map<String, Sinks.Many<DevinTriage>> sinks = new ConcurrentHashMap<>();
    private final Map<String, Disposable> work = new ConcurrentHashMap<>();
    private final Map<String, Disposable> requestWork = new ConcurrentHashMap<>();
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();
    private final Map<String, Integer> finalPolls = new ConcurrentHashMap<>();
    private final Map<String, Duration> delays = new ConcurrentHashMap<>();
    /** Where this connection's upload limit lies, as far as its answers have told. */
    private final UploadSizes uploadSizes = new UploadSizes();
    /** How long one message to Devin may be, as far as its answers have told. */
    private final MessageSizes messageSizes;
    /** Triages whose missing evidence is being sent right now, so that it is not sent twice. */
    private final Set<String> sendingMissing = ConcurrentHashMap.newKeySet();

    public DevinTriageUseCase(DevinApiPort devin, RepoSourcePort repos, TriageStorePort store,
            ClusterInboundPort cluster, WorkspaceInboundPort workspace, DeployScopeInboundPort deploys,
            DevinProperties properties, ObjectMapper mapper, Clock clock) {
        this.devin = devin;
        this.repos = repos;
        this.store = store;
        this.cluster = cluster;
        this.workspace = workspace;
        this.deploys = deploys;
        this.properties = properties;
        this.clock = clock;
        DevinProperties.Evidence limits = properties.evidence();
        List<Pattern> hidden = limits.redactPatterns().stream().map(Pattern::compile).toList();
        UnaryOperator<String> redactMore = text -> {
            String result = text;
            for (Pattern pattern : hidden) {
                result = pattern.matcher(result).replaceAll("[redacted]");
            }
            return result;
        };
        this.collector = new EvidenceCollector(cluster, mapper, new EvidenceCollector.Limits(limits.logTailLines(),
                limits.maxCommandChars(), limits.maxPods(), limits.configMaps()), redactMore);
        DevinProperties.Commands commands = properties.commands();
        // the order matters: a plain oc line is read-only oc, and the shell takes every other line
        this.relay = new CommandRelay(List.of(new OcKind(collector), new ShellKind(workspace::directory,
                commands.shellAllowed(), commands.timeout(), limits.maxCommandChars(), redactMore)));
        this.packager = new RepoPackager(limits.maxFileKilobytes() * 1024L, limits.maxRepoMegabytes() * 1024L * 1024L,
                limits.maxUploadBytes(), redactMore);
        this.playbooks = new PlaybookResolver(devin, store);
        this.production = properties.review().pattern();
        // a new session may not take messages for its first seconds; evidence parts are tried again
        this.partRetry = properties.poll().first().compareTo(Duration.ofSeconds(3)) < 0 ? properties.poll().first()
                : Duration.ofSeconds(3);
        this.messageSizes = new MessageSizes(limits.inlineChunkChars());
    }

    // ── start-up ─────────────────────────────────────────────────────────────

    @EventListener(ApplicationReadyEvent.class)
    public void resume() {
        for (DevinTriage triage : store.loadAll()) {
            DevinTriage current = triage;
            if (triage.stage() == TriageStage.GATHERING) {
                current = triage.fail(now(), "The app was closed while this triage was gathering evidence. Start it "
                        + "again.");
            } else if (triage.stage() == TriageStage.UPLOADING) {
                current = triage.fail(now(), "The app was closed while this triage was being sent to Devin. Press "
                        + "Send again.");
            }
            for (EvidenceRequest request : current.requests()) {
                if (request.status() == EvidenceRequest.Status.RUNNING) {
                    current = current.replaceRequest(request.withStatus(EvidenceRequest.Status.FAILED)
                            .withNote("The app was closed while this ran. Run it again."));
                }
            }
            if (current != triage) {
                store.save(current);
            }
            triages.put(current.id(), current);
            if (current.stage().watched() && current.sessionId() != null) {
                log.info("resuming watch of triage {} (session {})", current.id(), current.sessionId());
                schedulePoll(current.id(), Duration.ofSeconds(1));
            }
        }
    }

    // ── queries ──────────────────────────────────────────────────────────────

    @Override
    public Mono<DevinStatus> status(boolean check) {
        String apiHost = host(properties.baseUrl());
        boolean standIn = apiHost != null && (apiHost.equals("localhost") || apiHost.equals("127.0.0.1")
                || apiHost.equals("::1") || apiHost.equals("[::1]"));
        DevinStatus base = new DevinStatus(properties.configured(), properties.missing(), apiHost,
                properties.orgId(), properties.oauth().configured() ? "oauth" : properties.token() != null ? "token"
                        : null, null, standIn, properties.mode(), properties.commands().shellAllowed());
        if (!check || !base.configured()) {
            return Mono.just(base);
        }
        return devin.check()
                .map(proved -> base.withReachable(true, null))
                .onErrorResume(error -> Mono.just(base.withReachable(false, explain(error))));
    }

    @Override
    public Mono<List<DevinCheck>> checks(boolean probeUploads) {
        DevinCheck settings = properties.configured()
                ? DevinCheck.ok("settings", "Devin settings", "Calls go to " + host(properties.baseUrl())
                        + ", organization " + properties.orgId() + ", signing in with "
                        + (properties.oauth().configured() ? "an OAuth client." : "a token."))
                : DevinCheck.failed("settings", "Devin settings", properties.missing()
                        + " Put the settings in ~/.triage-agent/devin.properties, then restart the app.");

        Mono<List<DevinCheck>> devinChecks = !properties.configured()
                ? Mono.just(List.of())
                : devin.check().map(proved -> DevinCheck.ok("connect", "Reach Devin and sign in", proved))
                        .onErrorResume(error -> Mono.just(DevinCheck.failed("connect", "Reach Devin and sign in",
                                explain(error))))
                        .flatMap(connect -> {
                            if (!DevinCheck.OK.equals(connect.state())) {
                                return Mono.just(List.of(connect));
                            }
                            return Mono.zip(uploadCheck(probeUploads), playbookCheck())
                                    .map(both -> List.of(connect, both.getT1(), both.getT2()));
                        });

        Mono<DevinCheck> oc = cluster.status(true).map(status -> {
            if (!status.ocAvailable()) {
                return DevinCheck.failed("oc", "oc login", status.problem() != null ? status.problem()
                        : "The oc command was not found on this Mac.");
            }
            List<ClusterContext> contexts = status.contexts();
            long loggedIn = contexts.stream().filter(context -> ClusterContext.LOGIN_OK.equals(context.login())).count();
            if (loggedIn == 0) {
                return DevinCheck.failed("oc", "oc login", contexts.isEmpty()
                        ? "No cluster logins were found. In Terminal, run oc login for the cluster you triage."
                        : "None of the " + contexts.size() + " cluster logins works right now. In Terminal, run "
                                + "oc login for the cluster you triage.");
            }
            // an old login to some other cluster is normal, and the Clusters panel names it: not a limit of the flow
            String detail = loggedIn + " of " + contexts.size() + " cluster logins work.";
            return DevinCheck.ok("oc", "oc login", loggedIn < contexts.size() ? detail + " Log in again to the "
                    + "others before you triage there." : detail);
        }).onErrorResume(error -> Mono.just(DevinCheck.failed("oc", "oc login", explain(error))));

        Mono<DevinCheck> git = workspace.status().map(status -> status.gitAvailable()
                ? DevinCheck.ok("git", "git, for repositories Devin cannot see", (status.gitVersion() == null ? "git"
                        : status.gitVersion()) + " was found. owner/name is cloned from "
                        + (properties.git().baseUrl() != null ? properties.git().baseUrl() : status.gitBase()) + ".")
                : DevinCheck.warning("git", "git, for repositories Devin cannot see", "git was not found on this "
                        + "Mac. Only repositories that Devin has synced can be used."))
                .onErrorResume(error -> Mono.just(DevinCheck.warning("git", "git, for repositories Devin cannot see",
                        explain(error))));

        return Mono.zip(devinChecks, oc, git).map(all -> {
            List<DevinCheck> list = new ArrayList<>();
            list.add(settings);
            list.addAll(all.getT1());
            list.add(all.getT2());
            list.add(all.getT3());
            return list;
        });
    }

    private Mono<DevinCheck> uploadCheck(boolean probe) {
        String title = "Upload files to Devin";
        String fallback = " The app will send the evidence as messages instead, which works but holds less.";
        if (!properties.uploadsAllowed()) {
            return Mono.just(DevinCheck.warning("uploads", title, "Uploads are switched off in the settings."
                    + fallback));
        }
        if (!probe) {
            return Mono.just(DevinCheck.untested("uploads", title, "Not tried yet. Only sending a file tells whether "
                    + "uploads get through."));
        }
        byte[] probeFile = ("Triage Agent upload check, " + now() + ". Safe to delete.\n")
                .getBytes(StandardCharsets.UTF_8);
        return devin.upload("triage-agent-upload-check.txt", "text/plain", probeFile)
                .map(uploaded -> DevinCheck.ok("uploads", title, "A small test file was uploaded."))
                .onErrorResume(error -> Mono.just(DevinCheck.warning("uploads", title, "A small test file was "
                        + "refused: " + explain(error) + fallback)));
    }

    private Mono<DevinCheck> playbookCheck() {
        String title = "Devin playbooks";
        return devin.playbooks()
                .map(list -> DevinCheck.ok("playbooks", title, list.size() + (list.size() == 1 ? " playbook" : " playbooks")
                        + " can be picked, and a generated one is saved in Devin for reuse."))
                .onErrorResume(error -> Mono.just(DevinCheck.warning("playbooks", title, "Playbooks cannot be listed: "
                        + explain(error) + " A generated playbook goes into the prompt instead; to use your own, "
                        + "paste its id.")));
    }

    @Override
    public Mono<List<DeployEnvironment>> environments(String repository) {
        String named = repository == null ? "" : repository.strip();
        if (named.isEmpty()) {
            return Mono.just(List.of());
        }
        return Mono.fromCallable(() -> {
            Path folder = Path.of(named.replaceFirst("^~", System.getProperty("user.home")));
            if (!folder.isAbsolute()) {
                // a bare name, or owner/name: the folder of that name in the workspace
                String name = named.substring(named.lastIndexOf('/') + 1);
                if (!name.matches("[A-Za-z0-9_][A-Za-z0-9._-]*")) {
                    return List.<DeployEnvironment>of();
                }
                folder = workspace.directory().resolve(name);
            }
            return Files.isDirectory(folder) ? deploys.releases(folder) : List.<DeployEnvironment>of();
        }).subscribeOn(Schedulers.boundedElastic()).flatMap(found -> found.isEmpty() ? Mono.just(found)
                // the cluster of an environment is told apart by its API server address
                : cluster.status(false).map(status -> found.stream().map(environment -> {
                    if (environment.clusterUrl() == null) {
                        return environment;
                    }
                    String server = "api." + environment.clusterUrl().toLowerCase();
                    return status.contexts().stream()
                            .filter(context -> context.server() != null
                                    && context.server().toLowerCase().contains("//" + server))
                            .map(ClusterContext::name).findFirst().map(environment::withContext).orElse(environment);
                }).toList()).onErrorReturn(found));
    }

    @Override
    public Mono<List<Playbook>> playbooks() {
        if (!properties.configured()) {
            return Mono.just(List.of());
        }
        return devin.playbooks();
    }

    @Override
    public Playbook previewPlaybook(List<RepoTarget> repoTargets) {
        String body = PlaybookTemplate.body(repoTargets);
        String key = PlaybookTemplate.key(repoTargets, body);
        return new Playbook(store.playbookIds().get(key), PlaybookTemplate.title(repoTargets), body,
                PlaybookTemplate.macro(key));
    }

    @Override
    public List<DevinTriage> list() {
        return triages.values().stream().sorted(Comparator.comparing(DevinTriage::createdAt).reversed()).toList();
    }

    @Override
    public Mono<DevinTriage> get(String id) {
        return Mono.justOrEmpty(triages.get(id));
    }

    @Override
    public Flux<DevinTriage> watch(String id) {
        DevinTriage current = triages.get(id);
        if (current == null) {
            return Flux.empty();
        }
        // each event is the whole triage, so a slow watcher only needs the newest one; without this a
        // watcher that is busy writing the previous event would miss a change
        return Flux.concat(Mono.just(current), sink(id).asFlux().onBackpressureLatest());
    }

    @Override
    public Mono<Path> evidenceFile(String id, String name) {
        DevinTriage triage = triages.get(id);
        if (triage == null || triage.evidence().stream().noneMatch(item -> item.name().equals(name))) {
            return Mono.empty();
        }
        Path file = store.folder(id).resolve(name).normalize();
        return file.startsWith(store.folder(id)) && Files.isRegularFile(file) ? Mono.just(file) : Mono.empty();
    }

    @Override
    public Mono<String> patch(String id) {
        DevinTriage triage = triages.get(id);
        JsonNode output = triage == null || triage.session() == null ? null : triage.session().structuredOutput();
        JsonNode patch = output == null ? null : output.path("patch");
        return patch != null && patch.isTextual() && !patch.asText().isBlank()
                ? Mono.just(patch.asText().endsWith("\n") ? patch.asText() : patch.asText() + "\n") : Mono.empty();
    }

    // ── commands ─────────────────────────────────────────────────────────────

    @Override
    public Mono<DevinTriage> start(DevinTriageRequest asked) {
        return Mono.fromCallable(() -> {
            validate(asked);
            String guard = ProductionGuard.reason(production, asked.cluster());
            DevinTriageRequest request = guard == null ? asked : asked.withReview();
            Instant now = now();
            String id = "dt-" + ID_TIME.format(now) + "-" + HexFormat.of().formatHex(randomBytes(3));
            DevinTriage triage = DevinTriage.start(id, now, request.withoutImageData())
                    .withAutoCollect(request.autoCollect() && guard == null)
                    .withGuard(guard)
                    .log(now, TimelineEntry.STEP, "Started. Gathering evidence on this Mac.");
            if (guard != null) {
                triage = triage.log(now, TimelineEntry.STEP, guard);
            }
            triages.put(id, triage);
            store.save(triage);
            Disposable job = gather(id, request)
                    .flatMap(gathered -> request.reviewBeforeSending()
                            ? Mono.just(update(id, t -> t.moveTo(now(), TriageStage.REVIEW,
                                    "Evidence is ready. Look it over, then send it to Devin.")
                                    .log(now(), TimelineEntry.STEP, "Stopped for review before anything is sent.")))
                            : send(id))
                    .subscribeOn(Schedulers.boundedElastic())
                    .subscribe(ignored -> {
                    }, error -> failed(id, error));
            // a fast run may already have stored its session watcher; keep that one
            work.putIfAbsent(id, job);
            return triage;
        });
    }

    @Override
    public Mono<DevinTriage> launch(String id) {
        return Mono.defer(() -> {
            DevinTriage triage = require(id);
            boolean sendAgain = triage.stage() == TriageStage.FAILED && triage.sessionId() == null
                    && !triage.evidence().isEmpty();
            if (triage.stage() != TriageStage.REVIEW && !sendAgain) {
                return Mono.error(new IllegalStateException(triage.sessionId() != null
                        ? "This triage was already sent to Devin."
                        : "This triage has nothing to send. Start it again."));
            }
            DevinTriage moving = update(id, t -> t.moveTo(now(), TriageStage.UPLOADING, "Sending to Devin")
                    .withError(null)
                    .log(now(), TimelineEntry.STEP, sendAgain ? "Sending to Devin again."
                            : "Evidence approved; sending it to Devin."));
            work.put(id, send(id).subscribeOn(Schedulers.boundedElastic()).subscribe(ignored -> {
            }, error -> failed(id, error)));
            return Mono.just(moving);
        });
    }

    @Override
    public Mono<DevinTriage> message(String id, String text) {
        return message(id, text, List.of());
    }

    @Override
    public Mono<DevinTriage> message(String id, String text, List<ImageInput> images) {
        return Mono.defer(() -> {
            DevinTriage triage = require(id);
            List<ImageInput> pictures = images == null ? List.of() : images.stream().filter(Objects::nonNull).toList();
            if ((text == null || text.isBlank()) && pictures.isEmpty()) {
                return Mono.error(new IllegalArgumentException("Write a message first."));
            }
            if (triage.sessionId() == null) {
                return Mono.error(new IllegalStateException("There is no Devin session for this triage yet."));
            }
            if (pictures.size() > MAX_IMAGES) {
                return Mono.error(new IllegalArgumentException("Attach at most " + MAX_IMAGES + " screenshots."));
            }
            // evidence that went as text does not settle it: a file too large for this connection goes
            // as text as well, while a picture may still get through, so that is tried
            if (!pictures.isEmpty() && !properties.uploadsAllowed()) {
                return Mono.error(new IllegalStateException(NO_PICTURES));
            }
            // a picture says what to look at by itself
            String said = text == null || text.isBlank()
                    ? (pictures.size() == 1 ? "See the attached picture." : "See the attached pictures.") : text.strip();
            return uploadPictures(id, pictures)
                    .onErrorMap(DevinApiException.class, error -> noUploadsAtAll(error)
                            ? new IllegalStateException(NO_PICTURES, error)
                            : uploadsRefused(error) ? new IllegalStateException("The picture could not be uploaded ("
                                    + explain(error) + "). The message was not sent. Send it again without the "
                                    + "picture.", error) : error)
                    .flatMap(uploaded -> {
                        // the message is dated when it leaves, and in whole seconds as Devin dates
                        // its own, so an answer that comes back at once still reads as coming after it
                        Instant left = now().truncatedTo(ChronoUnit.SECONDS);
                        return say(id, triage.sessionId(), said, uploaded.stream().map(Attachment::url).toList(),
                                        UnaryOperator.identity())
                                .publishOn(Schedulers.boundedElastic())
                                .map(session -> {
                                    DevinTriage next = update(id, t -> t.withSession(merge(t.session(), session))
                                            .moveTo(now(), TriageStage.RUNNING, "Message sent; Devin is working")
                                            .withError(null)
                                            // the message keeps its pictures, so the chat can show them with it
                                            .log(left, TimelineEntry.USER, said,
                                                    uploaded.stream().map(Attachment::name).toList()));
                                    watchAgain(id);
                                    return next;
                                });
                    })
                    .onErrorMap(DevinApiException.class, error -> new IllegalStateException(explain(error), error));
        });
    }

    /**
     * Saves the pictures of a message with the triage's evidence and uploads them, in order.
     *
     * @return each of them as it was uploaded, for the message they go with
     */
    private Mono<List<Attachment>> uploadPictures(String id, List<ImageInput> pictures) {
        if (pictures.isEmpty()) {
            return Mono.just(List.of());
        }
        Path folder = store.folder(id);
        return Mono.fromCallable(() -> {
            // all of them are looked at before any is written or sent
            List<Decoded> decoded = new ArrayList<>();
            for (ImageInput picture : pictures) {
                Decoded one = decode(picture.dataUrl());
                if (one == null) {
                    throw new IllegalArgumentException((picture.name() == null || picture.name().isBlank()
                            ? "A picture" : picture.name()) + " is not a PNG, JPEG, GIF or WebP image under 10 MB.");
                }
                decoded.add(one);
            }
            int number = (int) require(id).evidence().stream()
                    .filter(item -> item.kind() == EvidenceItem.Kind.IMAGE).count();
            List<EvidenceItem> items = new ArrayList<>();
            for (int i = 0; i < decoded.size(); i++) {
                Decoded one = decoded.get(i);
                String given = pictures.get(i).name();
                String name = String.format("screenshot-%d.%s", ++number, one.extension());
                Files.write(folder.resolve(name), one.bytes());
                EvidenceItem item = new EvidenceItem(name, EvidenceItem.Kind.IMAGE, "Screenshot sent with a message"
                        + (given == null || given.isBlank() ? "" : " (" + given + ")"), null, one.bytes().length, true);
                update(id, t -> t.addEvidence(item));
                items.add(item);
            }
            return items;
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(Flux::fromIterable)
                .index()
                // a picture that got through at no size fails the message, with what to do about it
                .concatMap(numbered -> upload(id, folder, numbered.getT2())
                        .onErrorMap(PictureTooLarge.class, error -> new IllegalStateException(notSentWithAMessage(
                                pictures.get(numbered.getT1().intValue()).name(), error), error)))
                .collectList();
    }

    @Override
    public Mono<DevinTriage> cancel(String id) {
        return Mono.defer(() -> {
            DevinTriage triage = require(id);
            stopWork(id);
            if (triage.sessionId() == null || triage.stage() == TriageStage.DONE) {
                return Mono.just(update(id, t -> t.moveTo(now(), TriageStage.CANCELLED, "Stopped")
                        .withWatch(t.watching().due(null))
                        .log(now(), TimelineEntry.STEP, "Stopped by you.")));
            }
            return devin.terminate(triage.sessionId())
                    .publishOn(Schedulers.boundedElastic())
                    .map(session -> update(id, t -> t.withSession(merge(t.session(), session))
                            .moveTo(now(), TriageStage.CANCELLED, "Stopped; the Devin session was ended")
                            .withWatch(t.watching().due(null))
                            .log(now(), TimelineEntry.STEP, "Stopped by you; the Devin session was ended.")))
                    .onErrorMap(DevinApiException.class, error -> new IllegalStateException(
                            "Could not end the Devin session: " + explain(error), error));
        });
    }

    @Override
    public Mono<DevinTriage> refresh(String id) {
        return Mono.fromCallable(() -> {
            DevinTriage triage = require(id);
            if (triage.sessionId() == null) {
                throw new IllegalStateException("There is no Devin session for this triage.");
            }
            failures.remove(id);
            finalPolls.remove(id);
            DevinTriage next = update(id, t -> t.withError(null).log(now(), TimelineEntry.STEP,
                    "Checking the session again."));
            schedulePoll(id, Duration.ZERO);
            return next;
        });
    }

    // ── gathering ────────────────────────────────────────────────────────────

    private Mono<Boolean> gather(String id, DevinTriageRequest asked) {
        Path folder = store.folder(id);
        return scoped(id, asked).flatMap(request -> Mono.fromCallable(() -> {
            saveImages(id, request.images(), folder);
            EvidenceCollector.Collected collected = collector.collect(request.cluster(), folder,
                    item -> update(id, t -> t.addEvidence(item).log(now(), item.ok() ? TimelineEntry.STEP
                            : TimelineEntry.WARNING, (item.ok() ? "Collected " : "Command failed, kept its error: ")
                                    + item.command())));
            if (request.cluster().present() && collected.items().stream().noneMatch(EvidenceItem::ok)) {
                throw new IllegalStateException("None of the oc commands worked, so there is no cluster evidence. "
                        + "Check the namespace and your oc login, then start again.");
            }
            update(id, t -> t.withObservations(collected.observations()));
            bundle(id, folder);
            return true;
        })
                // the collector waits for each oc command, which only a worker thread may do
                .subscribeOn(Schedulers.boundedElastic())
                .then(Flux.fromIterable(request.repos()).filter(repo -> !repo.devinHasAccess())
                        .concatMap(repo -> packRepo(id, repo, folder)).then())
                .thenReturn(true));
    }

    /**
     * Works out from the deploy repositories which deployments belong to this triage, so logs are
     * collected from their pods and no others. A deploy repository found for a code repository but
     * not picked is added, so Devin gets it too. When the person named a workload, that is used as
     * it is.
     */
    private Mono<DevinTriageRequest> scoped(String id, DevinTriageRequest request) {
        ClusterTarget target = request.cluster();
        if (!target.present() || target.workload() != null) {
            return Mono.just(request);
        }
        update(id, t -> t.log(now(), TimelineEntry.STEP, "Reading the deploy repositories to find which deployments "
                + "to collect logs from."));
        DeployScopeInboundPort.Query query = new DeployScopeInboundPort.Query(
                request.repos().stream().map(RepoTarget::repo).toList(), target.namespace(), target.context(),
                target.valuesFile());
        return deploys.scope(query).publishOn(Schedulers.boundedElastic()).map(scope -> {
            List<RepoTarget> repos = new ArrayList<>(request.repos());
            for (DeployScope.DeployRepo deploy : scope.deployRepos()) {
                boolean picked = repos.stream().anyMatch(repo -> repo.shortName().equalsIgnoreCase(deploy.name()));
                if (!picked) {
                    RepoRef origin = RepoRef.ofOrigin(deploy.origin());
                    String reference = origin != null && origin.path() != null && origin.path().contains("/")
                            ? origin.path() : "local/" + deploy.name();
                    repos.add(new RepoTarget(reference, null, RepoTarget.Role.DEPLOY, false, deploy.path()));
                    update(id, t -> t.log(now(), TimelineEntry.STEP, "Added the deploy repository " + deploy.name()
                            + (deploy.forRepo() == null ? "" : " of " + RepoTarget.shortNameOf(deploy.forRepo()))
                            + ", which Devin gets as files."));
                }
            }
            scope.notes().forEach(note -> update(id, t -> t.log(now(), TimelineEntry.WARNING, note)));
            ClusterTarget next = target;
            if (scope.found()) {
                next = target.withWorkload(String.join(" ", scope.workloads()));
                for (DeployScope.Release release : scope.releases()) {
                    if (!release.workloads().isEmpty()) {
                        update(id, t -> t.log(now(), TimelineEntry.STEP, "Logs only from "
                                + String.join(", ", release.workloads()) + ", which " + release.repo() + " deploys to "
                                + release.namespace() + " (" + release.valuesFile() + ", " + release.how() + ")."));
                    }
                }
            } else {
                update(id, t -> t.log(now(), TimelineEntry.WARNING, "No deployment of the picked repositories was "
                        + "found for " + target.namespace() + ", so no pod logs will be collected. To get them, name "
                        + "the deployment under Options."));
            }
            DevinTriageRequest result = request.withScope(repos, next);
            update(id, t -> t.withRequest(result.withoutImageData()));
            return result;
        });
    }

    private void saveImages(String id, List<ImageInput> images, Path folder) {
        int index = 0;
        for (ImageInput image : images.stream().limit(MAX_IMAGES).toList()) {
            index++;
            Decoded decoded = decode(image.dataUrl());
            if (decoded == null) {
                update(id, t -> t.log(now(), TimelineEntry.WARNING, "Skipped an attachment that is not a PNG, JPEG, "
                        + "GIF or WebP image under 10 MB: " + image.name()));
                continue;
            }
            String name = String.format("screenshot-%d.%s", index, decoded.extension());
            try {
                Files.write(folder.resolve(name), decoded.bytes());
            } catch (IOException e) {
                throw new IllegalStateException("Could not save a screenshot: " + e.getMessage(), e);
            }
            EvidenceItem item = new EvidenceItem(name, EvidenceItem.Kind.IMAGE,
                    "Screenshot from the user" + (image.name() == null ? "" : " (" + image.name() + ")"), null,
                    decoded.bytes().length, true);
            update(id, t -> t.addEvidence(item));
        }
    }

    private record Decoded(byte[] bytes, String extension) {
    }

    static Decoded decode(String dataUrl) {
        if (dataUrl == null || !dataUrl.startsWith("data:image/")) {
            return null;
        }
        int comma = dataUrl.indexOf(',');
        int semicolon = dataUrl.indexOf(';');
        if (comma < 0 || semicolon < 0 || semicolon > comma || !dataUrl.substring(semicolon, comma).equals(";base64")) {
            return null;
        }
        String type = dataUrl.substring("data:image/".length(), semicolon).toLowerCase();
        String extension = switch (type) {
            case "png" -> "png";
            case "jpeg", "jpg" -> "jpg";
            case "gif" -> "gif";
            case "webp" -> "webp";
            default -> null;
        };
        if (extension == null) {
            return null;
        }
        try {
            byte[] bytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1));
            return bytes.length == 0 || bytes.length > MAX_IMAGE_BYTES ? null : new Decoded(bytes, extension);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Zips the cluster evidence with a manifest that says what was seen and what each file is. */
    private void bundle(String id, Path folder) {
        DevinTriage triage = require(id);
        List<EvidenceItem> files = triage.evidence().stream()
                .filter(item -> item.kind() == EvidenceItem.Kind.CLUSTER || item.kind() == EvidenceItem.Kind.LOGS)
                .toList();
        if (files.isEmpty()) {
            return;
        }
        StringBuilder manifest = new StringBuilder("# Cluster evidence\n\n")
                .append("Collected by Triage Agent on the user's machine with their own read-only oc login, at ")
                .append(now()).append(" (UTC).\n")
                .append("Credentials in the output were masked as [redacted]. Each file starts with the command "
                        + "that produced it.\n\n");
        ClusterTarget target = triage.request().cluster();
        if (target.environment() != null) {
            manifest.append("- environment: ").append(target.environment()).append('\n');
        }
        if (target.context() != null) {
            manifest.append("- oc context: ").append(target.context()).append('\n');
        }
        manifest.append("- namespace: ").append(target.namespace()).append('\n');
        if (target.workload() != null) {
            manifest.append("- asked about: ").append(String.join(", ", target.workloads())).append('\n');
        }
        if (!triage.observations().isEmpty()) {
            manifest.append("\n## What the collecting app noticed\n");
            triage.observations().forEach(line -> manifest.append("- ").append(line).append('\n'));
        }
        manifest.append("\n## Files\n\n| File | What it is | Command | Worked |\n| --- | --- | --- | --- |\n");
        for (EvidenceItem item : files) {
            manifest.append("| ").append(item.name()).append(" | ").append(item.description().replace("|", "/"))
                    .append(" | `").append(item.command() == null ? "" : item.command().replace("|", "/"))
                    .append("` | ").append(item.ok() ? "yes" : "no, the file holds the error").append(" |\n");
        }
        try {
            Files.writeString(folder.resolve(EvidenceBundle.MANIFEST), manifest.toString());
            long zipBytes = zip(folder, EvidenceBundle.NAME, EvidenceBundle.MANIFEST, files);
            long manifestBytes = Files.size(folder.resolve(EvidenceBundle.MANIFEST));
            update(id, t -> t.addEvidence(new EvidenceItem(EvidenceBundle.MANIFEST, EvidenceItem.Kind.MANIFEST,
                    "What the app noticed and what each evidence file is", null, manifestBytes, true))
                    .addEvidence(new EvidenceItem(EvidenceBundle.NAME, EvidenceItem.Kind.BUNDLE,
                            "All cluster files above in one zip, as it is uploaded to Devin", null, zipBytes, true)));
        } catch (IOException e) {
            throw new IllegalStateException("Could not write the evidence bundle: " + e.getMessage(), e);
        }
    }

    /** Writes {@code zipName} holding the manifest (when given) and the files. Returns its size. */
    private static long zip(Path folder, String zipName, String manifestName, List<EvidenceItem> files)
            throws IOException {
        Path zipFile = folder.resolve(zipName);
        try (OutputStream out = Files.newOutputStream(zipFile); ZipOutputStream zip = new ZipOutputStream(out)) {
            if (manifestName != null) {
                zip.putNextEntry(new ZipEntry(manifestName));
                zip.write(Files.readAllBytes(folder.resolve(manifestName)));
                zip.closeEntry();
            }
            for (EvidenceItem item : files) {
                zip.putNextEntry(new ZipEntry(item.name()));
                zip.write(Files.readAllBytes(folder.resolve(item.name())));
                zip.closeEntry();
            }
        }
        return Files.size(zipFile);
    }

    private Mono<Void> packRepo(String id, RepoTarget repo, Path folder) {
        Path checkouts = folder.resolve("checkouts");
        return Mono.fromRunnable(() -> update(id, t -> t.log(now(), TimelineEntry.STEP, "Devin cannot see "
                + repo.repo() + ", so fetching " + repo.describeBranch() + " on this Mac to upload it.")))
                .then(Mono.fromCallable(() -> Files.createDirectories(checkouts)))
                .flatMap(dir -> repos.checkout(repo, dir))
                .flatMap(checkout -> Mono.fromCallable(() -> packager.pack(checkout, repo.shortName(),
                        part -> folder.resolve(RepoArchiveName.part(repo, part))))
                        .subscribeOn(Schedulers.boundedElastic()))
                .doOnNext(result -> {
                    int parts = result.archives().size();
                    for (int i = 0; i < parts; i++) {
                        Path archive = result.archives().get(i);
                        String what = "Contents of " + repo.repo() + " (" + repo.describeBranch() + ")"
                                + (parts > 1 ? ", part " + (i + 1) + " of " + parts : "") + ": " + result.files()
                                + " files, " + result.skipped() + " left out, " + result.redactedFiles()
                                + " with credentials masked";
                        long size = sizeOf(archive);
                        update(id, t -> t.addEvidence(new EvidenceItem(archive.getFileName().toString(),
                                EvidenceItem.Kind.REPOSITORY, what, null, size, true)));
                    }
                    update(id, t -> t.log(now(), TimelineEntry.STEP, "Packaged " + repo.repo() + " (" + result.files()
                            + " files, " + kilobytes(result.bytes()) + (parts > 1 ? ", in " + parts + " parts" : "")
                            + ")."));
                })
                .doFinally(signal -> deleteQuietly(checkouts))
                .then()
                .onErrorResume(error -> {
                    String reason = explain(error);
                    update(id, t -> t.log(now(), TimelineEntry.WARNING, "Could not package " + repo.repo() + ": "
                            + reason + " Devin will be told it is missing."));
                    return Mono.empty();
                });
    }

    // ── sending ──────────────────────────────────────────────────────────────

    /** What reached Devin as files, and what has to follow as messages. */
    private record Delivery(List<String> parts) {
    }

    private Mono<DevinTriage> send(String id) {
        if (!properties.configured()) {
            return Mono.error(new IllegalStateException("Devin is not set up yet. " + properties.missing()));
        }
        return Mono.fromCallable(() -> update(id, t -> t.moveTo(now(), TriageStage.UPLOADING,
                "Sending the evidence to Devin")))
                .then(Mono.defer(() -> deliver(id)))
                .flatMap(delivery -> {
                    DevinTriage triage = require(id);
                    return playbooks.resolve(triage.request().playbook(), triage.request().repos())
                            .publishOn(Schedulers.boundedElastic())
                            .map(playbook -> update(id, t -> t.withPlaybook(playbook)
                                    .log(now(), playbook.note() != null ? TimelineEntry.WARNING : TimelineEntry.STEP,
                                            describe(playbook))))
                            .flatMap(ready -> createSession(id, newSession(ready, delivery.parts().size())))
                            .publishOn(Schedulers.boundedElastic())
                            .flatMap(session -> {
                                update(id, t -> t.withSession(session)
                                        .moveTo(now(), TriageStage.STARTING, "Devin is starting a machine")
                                        .log(now(), TimelineEntry.STEP, "Devin session started: " + session.url()));
                                return sendParts(id, session.sessionId(), delivery.parts());
                            });
                })
                .map(ignored -> {
                    schedulePoll(id, properties.poll().first());
                    return require(id);
                });
    }

    /**
     * Uploads what can be uploaded and works out what has to go as text. One file's refusal says
     * nothing about the next, so each file is tried:
     * <ul>
     * <li>a connection that has no uploads at all (not routed, or not allowed for this account)
     * switches the whole triage to text;</li>
     * <li>a file that is too large for this connection goes as text, except a picture: that goes as
     * a smaller copy, or not at all;</li>
     * <li>a file refused for another lasting reason, such as its type, goes as text, and a picture
     * is left out;</li>
     * <li>a failure that may pass (network, a server error) fails the send, so it can be tried again.</li>
     * </ul>
     */
    private Mono<Delivery> deliver(String id) {
        Path folder = store.folder(id);
        List<EvidenceItem> wanted = require(id).evidence().stream()
                .filter(item -> item.kind() == EvidenceItem.Kind.BUNDLE && item.name().equals(EvidenceBundle.NAME)
                        || item.kind() == EvidenceItem.Kind.REPOSITORY || item.kind() == EvidenceItem.Kind.IMAGE)
                .toList();
        boolean[] blocked = {!properties.uploadsAllowed()};
        // the pictures whose refusal the timeline already explains, so each is reported once
        Set<String> tooLarge = ConcurrentHashMap.newKeySet();
        if (blocked[0] && !wanted.isEmpty()) {
            update(id, t -> t.log(now(), TimelineEntry.STEP, "Uploads are switched off in the settings, so the "
                    + "evidence goes to Devin as messages."));
        }
        return Flux.fromIterable(wanted)
                .concatMap(item -> {
                    if (blocked[0] || require(id).attached(item.name())) {
                        return Mono.empty();
                    }
                    return upload(id, folder, item).onErrorResume(PictureTooLarge.class, error -> {
                        tooLarge.add(item.name());
                        update(id, t -> t.log(now(), TimelineEntry.WARNING, notSent(item.name(), error)));
                        return Mono.empty();
                    }).onErrorResume(DevinApiException.class, error -> {
                        // a picture never gets here for its size: smaller copies of it were tried instead
                        if (tooLarge(error)) {
                            update(id, t -> t.log(now(), TimelineEntry.WARNING, item.name() + " is too large for "
                                    + "this connection (" + how(error) + " at " + kilobytes(item.bytes()) + "). It "
                                    + "is sent as text instead, as far as it fits."
                                    + (item.kind() == EvidenceItem.Kind.REPOSITORY && item.bytes() > 2 * 1024 * 1024
                                            ? " A lower triage.devin.evidence.max-upload-megabytes makes the parts "
                                                    + "of a repository smaller." : "")));
                            return Mono.empty();
                        }
                        if (noUploadsAtAll(error)) {
                            blocked[0] = true;
                            update(id, t -> t.log(now(), TimelineEntry.WARNING, "This connection does not allow file "
                                    + "uploads (" + explain(error) + "). Sending the evidence as messages instead."));
                            return Mono.empty();
                        }
                        if (uploadsRefused(error)) {
                            boolean picture = item.kind() == EvidenceItem.Kind.IMAGE;
                            if (picture) {
                                tooLarge.add(item.name());
                            }
                            update(id, t -> t.log(now(), TimelineEntry.WARNING, "The upload of " + item.name()
                                    + " was refused (" + explain(error) + "). " + (picture
                                            ? "Devin will be told it does not have the picture."
                                            : "It is sent as text instead, as far as it fits.")));
                            return Mono.empty();
                        }
                        return Mono.error(error);
                    });
                })
                .then(Mono.fromCallable(() -> {
                    DevinTriage triage = require(id);
                    List<EvidenceItem> asText = new ArrayList<>();
                    if (triage.evidence().stream().anyMatch(item -> item.name().equals(EvidenceBundle.NAME))
                            && !triage.attached(EvidenceBundle.NAME)) {
                        triage.evidence().stream().filter(item -> item.kind() == EvidenceItem.Kind.CLUSTER
                                || item.kind() == EvidenceItem.Kind.LOGS || item.kind() == EvidenceItem.Kind.MANIFEST)
                                .filter(item -> !item.name().startsWith(MORE_PREFIX)).forEach(asText::add);
                    }
                    triage.evidence().stream().filter(item -> item.kind() == EvidenceItem.Kind.REPOSITORY
                            || item.kind() == EvidenceItem.Kind.IMAGE)
                            .filter(item -> !triage.attached(item.name())).forEach(asText::add);
                    if (asText.stream().allMatch(item -> item.kind() == EvidenceItem.Kind.IMAGE)) {
                        update(id, t -> {
                            DevinTriage next = t.withDelivery(DevinTriage.ATTACHED);
                            for (EvidenceItem image : asText) {
                                if (!tooLarge.contains(image.name())) {
                                    next = next.log(now(), TimelineEntry.WARNING, "Not sent to Devin: " + image.name()
                                            + " (an image cannot be sent without uploads).");
                                }
                            }
                            return next;
                        });
                        return new Delivery(List.of());
                    }
                    InlineEvidence.Result inline = InlineEvidence.build(folder, asText,
                            properties.evidence().inlineMaxChars(), messageSizes.limit());
                    update(id, t -> {
                        DevinTriage next = t.withDelivery(DevinTriage.INLINE);
                        for (String line : inline.leftOut()) {
                            if (tooLarge.stream().noneMatch(name -> line.startsWith(name + " ("))) {
                                next = next.log(now(), TimelineEntry.WARNING, "Not sent to Devin: " + line + ".");
                            }
                        }
                        return next;
                    });
                    return new Delivery(inline.messages());
                }).subscribeOn(Schedulers.boundedElastic()));
    }

    /** A refusal that will be the same next time for this file: the route, the method or the content is not allowed. */
    private static boolean uploadsRefused(DevinApiException error) {
        int status = error.status();
        return status >= 400 && status < 500 && status != 401 && status != 408 && status != 429 || status == 501;
    }

    /** No file will get through: uploads are not routed on this connection, or not allowed for this account. */
    private static boolean noUploadsAtAll(DevinApiException error) {
        int status = error.status();
        return status == 403 || status == 404 || status == 405 || status == 501;
    }

    /**
     * The file is more than this connection takes: it said so (413), or it closed the connection
     * while the file was going out, which is how some gateways say the same.
     */
    private static boolean tooLarge(DevinApiException error) {
        return error.status() == 413 || error.cutOff();
    }

    /** How the connection refused a file for its size, in a few words for the timeline. */
    private static String how(DevinApiException error) {
        return error.status() == 413 ? "413" : "connection closed";
    }

    /**
     * Uploads one gathered file. A picture that this connection refuses for its size goes as a
     * smaller copy instead, because a picture cannot follow as text; when no copy gets through
     * either, this fails with {@link PictureTooLarge}.
     */
    private Mono<Attachment> upload(String id, Path folder, EvidenceItem item) {
        return Mono.fromCallable(() -> Files.readAllBytes(folder.resolve(item.name())))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(bytes -> devin.upload(item.name(), contentType(item.name()), bytes)
                        .map(uploaded -> new Uploaded(new Attachment(item.name(), uploaded.url(), bytes.length), null))
                        .doOnNext(sent -> uploadSizes.took(bytes.length))
                        .doOnError(DevinApiException.class, error -> {
                            if (tooLarge(error)) {
                                uploadSizes.refused(bytes.length);
                            }
                        })
                        .onErrorResume(DevinApiException.class, error -> tooLarge(error)
                                && item.kind() == EvidenceItem.Kind.IMAGE
                                        ? uploadSmaller(folder, item, bytes, bytes.length, how(error))
                                                .map(copy -> new Uploaded(copy, how(error)))
                                        : Mono.error(error)))
                .publishOn(Schedulers.boundedElastic())
                .doOnNext(sent -> update(id, t -> t.addAttachment(sent.attachment()).log(now(), TimelineEntry.STEP,
                        sent.refusedAsItIs() == null
                                ? "Uploaded " + item.name() + " (" + kilobytes(sent.attachment().bytes()) + ")."
                                : item.name() + " was too large for this connection (" + sent.refusedAsItIs() + " at "
                                        + kilobytes(item.bytes()) + "), so a smaller copy was sent instead ("
                                        + kilobytes(sent.attachment().bytes()) + ").")))
                .map(Uploaded::attachment);
    }

    /**
     * @param refusedAsItIs how the connection refused the file at its own size, when a smaller copy went
     *                      instead; null when the file went as it is
     */
    private record Uploaded(Attachment attachment, String refusedAsItIs) {
    }

    /** A picture this connection refuses for its size, whatever was tried. */
    private static final class PictureTooLarge extends RuntimeException {

        /** The size of the smallest upload that was refused. */
        private final long refused;
        /** Smaller copies were tried; false when none could be made. */
        private final boolean shrunk;
        /** How the connection refused it last, see {@link #how}. */
        private final String how;

        PictureTooLarge(long refused, boolean shrunk, String how) {
            super("the picture is too large for this connection (" + how + " at " + kilobytes(refused) + ")");
            this.refused = refused;
            this.shrunk = shrunk;
            this.how = how;
        }
    }

    /**
     * Tries smaller copies of a picture, one upload each, until this connection takes one. Each copy
     * aims at a clear step under the size that was just refused, or at a size this connection is
     * already known to take, so the copy that gets through is close to the largest that can. The
     * copy is kept next to the original, which stays as it is. Only a refusal for size moves on to
     * the next size; any other failure is passed on.
     *
     * @param refused the size of the upload that was just refused
     * @param how     how it was refused, see {@link #how}
     */
    private Mono<Attachment> uploadSmaller(Path folder, EvidenceItem item, byte[] original, long refused,
            String how) {
        String name = smallerName(item.name());
        Path file = folder.resolve(name);
        // a copy that was refused is of no use, so it is removed, on a worker thread
        Mono<Attachment> givenUp = Mono.fromRunnable(() -> deleteQuietly(file))
                .subscribeOn(Schedulers.boundedElastic())
                .then(Mono.error(() -> new PictureTooLarge(refused, refused < original.length, how)));
        long budget = uploadSizes.next(refused, SMALLEST_PICTURE_BYTES);
        if (budget <= 0) {
            return givenUp;
        }
        // the sizes tell where this connection's limit lies, which nothing else does
        log.info("{} was refused for its size ({}) at {} bytes; trying a copy of at most {} bytes", item.name(),
                how, refused, budget);
        return Mono.fromCallable(() -> {
            Optional<byte[]> copy = PictureShrinker.shrink(original, budget);
            if (copy.isPresent()) {
                Files.write(file, copy.get());
            }
            return copy;
        }).subscribeOn(Schedulers.boundedElastic())
                .flatMap(copy -> copy.isEmpty() ? givenUp
                        : devin.upload(name, "image/jpeg", copy.get())
                                .map(uploaded -> new Attachment(item.name(), uploaded.url(), copy.get().length, name))
                                .doOnNext(sent -> uploadSizes.took(copy.get().length))
                                .onErrorResume(DevinApiException.class, error -> {
                                    if (!tooLarge(error)) {
                                        return Mono.error(error);
                                    }
                                    uploadSizes.refused(copy.get().length);
                                    return uploadSmaller(folder, item, original, copy.get().length, how(error));
                                }));
    }

    /** The file name of the smaller copy of a picture: screenshot-1.png gives screenshot-1-small.jpg. */
    static String smallerName(String name) {
        int dot = name.lastIndexOf('.');
        return (dot < 0 ? name : name.substring(0, dot)) + "-small.jpg";
    }

    /** The timeline line for a picture of the triage that this connection took at no size. */
    private static String notSent(String name, PictureTooLarge error) {
        return (error.shrunk
                ? name + " could not be sent: this connection refuses uploads even at " + kilobytes(error.refused)
                        + " (" + error.how + ")."
                : name + " is too large for this connection (" + error.how + " at " + kilobytes(error.refused)
                        + ") and could not be made smaller, so it was not sent.")
                + " Devin will be told it does not have the picture.";
    }

    /** What the person reads when the picture of a message got through at no size. */
    private static String notSentWithAMessage(String given, PictureTooLarge error) {
        return (given == null || given.isBlank() ? "A picture" : given)
                + (error.shrunk
                        ? " is too large for this connection even when made smaller (" + error.how + " at "
                                + kilobytes(error.refused) + ")."
                        : " is too large for this connection (" + error.how + " at " + kilobytes(error.refused)
                                + ") and could not be made smaller.")
                + " The message was not sent. Send it again without the picture.";
    }

    /**
     * Starts the session. A prompt Devin refuses for its length is cut like any message that is too
     * long: the session starts with the first part, which asks Devin to wait, and the rest follows
     * as messages before anything else is sent.
     */
    private Mono<DevinSession> createSession(String id, NewSession session) {
        return createSession(id, session, List.of(session.prompt()));
    }

    private Mono<DevinSession> createSession(String id, NewSession session, List<String> parts) {
        String first = parts.get(0);
        NewSession opening = parts.size() == 1 ? session : new NewSession(first, session.repos(), session.title(),
                session.tags(), session.maxAcuLimit(), session.playbookId(), session.attachmentUrls(),
                session.structuredOutputSchema(), session.devinMode());
        return createWithOptions(id, opening).map(Optional::of)
                .onErrorResume(MessageSizes::tooLong, error -> {
                    if (!messageSizes.refused(first.length(), error.getMessage())) {
                        return Mono.error(error);
                    }
                    int limit = messageSizes.limit();
                    return Mono.fromRunnable(() -> update(id, t -> t.log(now(), TimelineEntry.STEP,
                                    "Devin takes a shorter prompt than the app wrote (" + firstLine(error.getMessage())
                                            + "). It now goes in parts of at most " + limit + " characters: the "
                                            + "session starts with the first, and the rest follows as messages.")))
                            .subscribeOn(Schedulers.boundedElastic())
                            .thenReturn(Optional.<DevinSession>empty());
                })
                .flatMap(created -> created.isEmpty()
                        // refused for its length: once more, cut to what was just learned
                        ? createSession(id, session, LongMessage.split(session.prompt(), messageSizes.limit()))
                        : Flux.fromIterable(parts.subList(1, parts.size()))
                                .concatMap(part -> say(id, created.get().sessionId(), part, List.of(), whileStarting()))
                                .then(Mono.just(created.get())));
    }

    /**
     * Creates the session. When Devin refuses the request itself (an option this organization's Devin
     * does not take), it is tried once more with only the options every Devin takes.
     */
    private Mono<DevinSession> createWithOptions(String id, NewSession session) {
        return devin.createSession(session).onErrorResume(DevinApiException.class, error -> {
            boolean hasExtras = session.tags() != null || session.maxAcuLimit() != null || session.devinMode() != null;
            // a prompt that is too long stays too long without the options
            if ((error.status() != 400 && error.status() != 422) || !hasExtras || MessageSizes.tooLong(error)) {
                return Mono.error(error);
            }
            update(id, t -> t.log(now(), TimelineEntry.WARNING, "Devin refused the session options ("
                    + error.getMessage() + "). Starting it without tags, spending cap and mode."));
            return devin.createSession(new NewSession(session.prompt(), session.repos(), session.title(), null, null,
                    session.playbookId(), session.attachmentUrls(), session.structuredOutputSchema(), null));
        });
    }

    private NewSession newSession(DevinTriage triage, int evidenceParts) {
        DevinTriageRequest request = triage.request();
        PlaybookInfo playbook = triage.playbook();
        String prompt = TriagePrompt.build(request, triage.evidence(), triage.attachments(), triage.observations(),
                playbook.source() == PlaybookInfo.Source.INLINE ? playbook.body() : null, evidenceParts,
                relay.offers(scope(triage)));
        List<String> repoNames = request.repos().stream().filter(RepoTarget::devinHasAccess).map(RepoTarget::repo)
                .distinct().toList();
        Integer acuLimit = request.maxAcuLimit() != null && request.maxAcuLimit() > 0 ? request.maxAcuLimit()
                : properties.maxAcuLimit() > 0 ? Integer.valueOf(properties.maxAcuLimit()) : null;
        List<String> tags = new ArrayList<>(properties.tags());
        tags.add(triage.id());
        return new NewSession(prompt, repoNames.isEmpty() ? null : repoNames, TriagePrompt.title(request), tags,
                acuLimit, playbook.playbookId(),
                triage.attachments().stream().map(Attachment::url).toList(), TriageOutput.SCHEMA,
                request.mode() != null ? request.mode() : properties.mode());
    }

    /**
     * Sends one message to Devin. Devin refuses a message that is too long (30,000 characters or
     * more), so a longer one goes as several, each saying which part it is. When Devin refuses one
     * for its length all the same, because its limit is lower than the app thought, the limit it
     * names is taken over, the message is cut to it and sent again: sending it once more as it was
     * would only be refused once more.
     *
     * @param urls files that go with the message; with a message in parts they go with the last
     * @param each applied to the sending of each single message, for example to try again
     * @return the session as Devin gave it back with the last message sent
     */
    private Mono<DevinSession> say(String id, String sessionId, String text, List<String> urls,
            UnaryOperator<Mono<DevinSession>> each) {
        return Mono.defer(() -> {
            List<String> parts = LongMessage.split(text, messageSizes.limit());
            if (parts.size() > 1) {
                return Flux.range(0, parts.size())
                        .concatMap(index -> say(id, sessionId, parts.get(index),
                                index == parts.size() - 1 ? urls : List.of(), each))
                        .last();
            }
            // deferred, so that trying again sends again whatever the adapter does when it is called
            Mono<DevinSession> sending = Mono.defer(() -> devin.sendMessage(sessionId, text, urls));
            return each.apply(sending).onErrorResume(MessageSizes::tooLong, error -> {
                if (!messageSizes.refused(text.length(), error.getMessage())) {
                    return Mono.error(error);
                }
                int limit = messageSizes.limit();
                return Mono.fromRunnable(() -> update(id, t -> t.log(now(), TimelineEntry.STEP,
                                "Devin takes shorter messages than the app sent (" + firstLine(error.getMessage())
                                        + "). Messages now go in parts of at most " + limit + " characters.")))
                        .subscribeOn(Schedulers.boundedElastic())
                        .then(Mono.defer(() -> say(id, sessionId, text, urls, each)));
            });
        });
    }

    /**
     * How a message is sent right after the session was created: a new session may not take messages
     * for its first seconds, so a refusal is tried again a few times. Not a refusal of the
     * credentials, and not one for the length of the message: the same message would be refused the
     * same way, so {@link #say} cuts it instead.
     */
    private UnaryOperator<Mono<DevinSession>> whileStarting() {
        return sending -> sending.retryWhen(Retry.backoff(4, partRetry)
                .filter(error -> error instanceof DevinApiException api && api.status() != 401
                        && api.status() != 403 && !MessageSizes.tooLong(error))
                .onRetryExhaustedThrow((spec, signal) -> signal.failure()));
    }

    /** Sends the evidence messages in order. A part that cannot be sent is reported; the rest still go. */
    private Mono<Boolean> sendParts(String id, String sessionId, List<String> parts) {
        if (parts.isEmpty()) {
            return Mono.just(true);
        }
        int[] sent = {0};
        return Flux.range(0, parts.size())
                .concatMap(index -> say(id, sessionId, parts.get(index), List.of(), whileStarting())
                        .publishOn(Schedulers.boundedElastic())
                        .doOnNext(session -> sent[0]++)
                        .then()
                        // kept, so it can be sent again into the session once Devin takes messages
                        .onErrorResume(error -> Mono.<Void>fromRunnable(() -> {
                            String kept = keepUnsent(id, index + 1, parts.get(index));
                            update(id, t -> (kept == null ? t : t.withUnsent(plus(t.unsent(), kept)))
                                    .log(now(), TimelineEntry.ERROR, "Evidence part " + (index + 1) + " of "
                                            + parts.size() + " could not be sent: " + explain(error)));
                        }).subscribeOn(Schedulers.boundedElastic())))
                .then(Mono.fromCallable(() -> {
                    boolean all = sent[0] == parts.size();
                    update(id, t -> t.log(now(), all ? TimelineEntry.STEP : TimelineEntry.WARNING,
                            "Sent the evidence to Devin as " + sent[0] + " of " + parts.size() + " messages."
                                    + (all || t.unsent().isEmpty() ? ""
                                            : " The rest is kept on this Mac and can be sent again.")));
                    return true;
                }));
    }

    static final String UNSENT_PREFIX = "unsent-evidence-";

    /** Writes an evidence message that could not be sent into the triage's folder. Null when that fails too. */
    private String keepUnsent(String id, int number, String text) {
        String name = UNSENT_PREFIX + number + ".txt";
        try {
            Files.writeString(store.folder(id).resolve(name), text);
            return name;
        } catch (IOException e) {
            log.warn("could not keep evidence part {} of triage {} for sending again: {}", number, id, e.toString());
            return null;
        }
    }

    private static List<String> plus(List<String> names, String name) {
        List<String> next = new ArrayList<>(names);
        next.remove(name);
        next.add(name);
        return next;
    }

    private static List<String> minus(List<String> names, String name) {
        return names.stream().filter(existing -> !existing.equals(name)).toList();
    }

    @Override
    public Mono<DevinTriage> sendMissing(String id) {
        return Mono.defer(() -> {
            DevinTriage triage = require(id);
            if (triage.sessionId() == null) {
                return Mono.error(new IllegalStateException("There is no Devin session for this triage yet."));
            }
            List<String> missing = triage.unsent();
            if (missing.isEmpty()) {
                return Mono.error(new IllegalStateException("All of the evidence has reached Devin."));
            }
            if (!sendingMissing.add(id)) {
                return Mono.error(new IllegalStateException("The missing evidence is being sent right now."));
            }
            Path folder = store.folder(id);
            int[] sent = {0};
            return Flux.fromIterable(missing)
                    .concatMap(name -> Mono.fromCallable(() -> Optional.ofNullable(readUnsent(folder.resolve(name))))
                            .subscribeOn(Schedulers.boundedElastic())
                            // a file that is gone cannot be sent, and is not asked for again
                            .flatMap(text -> text.isEmpty() ? Mono.just(Optional.<DevinSession>empty())
                                    : say(id, triage.sessionId(), text.get(), List.of(), UnaryOperator.identity())
                                            .map(Optional::of))
                            .publishOn(Schedulers.boundedElastic())
                            .doOnNext(session -> {
                                // one at a time, so a failure half way leaves exactly what is still missing
                                update(id, t -> {
                                    DevinTriage next = t.withUnsent(minus(t.unsent(), name));
                                    return session.isPresent() ? next.withSession(merge(t.session(), session.get()))
                                            : next;
                                });
                                if (session.isPresent()) {
                                    sent[0]++;
                                }
                                try {
                                    Files.deleteIfExists(folder.resolve(name));
                                } catch (IOException e) {
                                    log.debug("could not remove {}: {}", name, e.toString());
                                }
                            }))
                    .then(Mono.fromCallable(() -> {
                        DevinTriage next = update(id, t -> t.withError(null)
                                .moveTo(now(), TriageStage.RUNNING, "Evidence sent; Devin is working")
                                .log(now(), TimelineEntry.STEP, sent[0] == 1
                                        ? "Sent the evidence message that had not reached Devin."
                                        : "Sent the " + sent[0] + " evidence messages that had not reached Devin."));
                        watchAgain(id);
                        return next;
                    }))
                    .onErrorMap(DevinApiException.class, error -> new IllegalStateException(explain(error), error))
                    .doFinally(signal -> sendingMissing.remove(id));
        });
    }

    /** The text of an evidence message kept for sending again; null when the file is gone. */
    private static String readUnsent(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            return null;
        }
    }

    // ── more evidence, after the start ───────────────────────────────────────

    static final String MORE_PREFIX = "more-";
    private static final String COLLECTING = "Collecting what was asked for on this Mac";

    @Override
    public Mono<DevinTriage> approve(String id, String requestId) {
        return Mono.fromCallable(() -> {
            DevinTriage triage = require(id);
            EvidenceRequest request = triage.request(requestId);
            if (request == null) {
                throw new IllegalArgumentException("There is no such request.");
            }
            if (!request.open()) {
                throw new IllegalStateException("That request was already handled.");
            }
            if (triage.sessionId() == null || triage.stage() == TriageStage.CANCELLED) {
                throw new IllegalStateException("There is no running Devin session to send the output to.");
            }
            return startRequest(id, request, "Running " + count(request) + " Devin asked for.");
        });
    }

    @Override
    public Mono<DevinTriage> decline(String id, String requestId) {
        return Mono.defer(() -> {
            DevinTriage triage = require(id);
            EvidenceRequest request = triage.request(requestId);
            if (request == null) {
                return Mono.error(new IllegalArgumentException("There is no such request."));
            }
            if (!request.open()) {
                return Mono.error(new IllegalStateException("That request was already handled."));
            }
            if (triage.sessionId() == null) {
                return Mono.error(new IllegalStateException("There is no Devin session for this triage."));
            }
            return say(id, triage.sessionId(), "The person decided not to run those commands. Continue "
                    + "with the evidence you have. If you cannot conclude without them, say what is missing in "
                    + "needs_human.", List.of(), UnaryOperator.identity())
                    .publishOn(Schedulers.boundedElastic())
                    .map(session -> {
                        DevinTriage next = update(id, t -> t.withSession(merge(t.session(), session))
                                .replaceRequest(request.withStatus(EvidenceRequest.Status.DECLINED)
                                        .withNote("Declined; Devin was told to continue without it."))
                                .moveTo(now(), TriageStage.RUNNING, "Devin is working")
                                .log(now(), TimelineEntry.STEP, "You declined Devin's request for more evidence."));
                        watchAgain(id);
                        return next;
                    }).onErrorMap(DevinApiException.class, error -> new IllegalStateException(explain(error), error));
        });
    }

    @Override
    public Mono<DevinTriage> collect(String id, List<String> commandLines) {
        return Mono.fromCallable(() -> {
            DevinTriage triage = require(id);
            if (triage.sessionId() == null || triage.stage() == TriageStage.CANCELLED) {
                throw new IllegalStateException("There is no running Devin session to send the output to.");
            }
            List<String> lines = new ArrayList<>();
            for (String typed : commandLines == null ? List.<String>of() : commandLines) {
                String line = typedLine(typed);
                if (!line.isEmpty() && lines.size() < EvidenceRequest.MAX_COMMANDS && !lines.contains(line)) {
                    lines.add(line);
                }
            }
            if (lines.isEmpty()) {
                throw new IllegalArgumentException("Write at least one command, for example: oc get pods");
            }
            EvidenceRequest request = newRequest(triage, EvidenceRequest.USER, null, lines);
            if (!request.runnable()) {
                throw new IllegalArgumentException(request.commands().get(0).reason());
            }
            update(id, t -> t.addRequest(request));
            // what the person typed themselves is approved by them, whatever kind of command it is
            return startRequest(id, request, "Running " + count(request) + " you asked for.");
        });
    }

    /**
     * A line the user typed, as a command line. An oc command may be written without {@code oc} in
     * front, as it always could be: {@code get pods} is {@code oc get pods}. Any other first word
     * is the name of a program.
     */
    private static String typedLine(String typed) {
        String line = EvidenceRequestParser.clean(typed);
        List<String> words = EvidenceRequestParser.words(line);
        return !words.isEmpty() && OcPolicy.startsCommand(words.get(0)) ? "oc " + line : line;
    }

    @Override
    public Mono<DevinTriage> autoCollect(String id, boolean enabled) {
        return withoutAsking(id, enabled, t -> t.withAutoCollect(enabled), enabled
                ? "Auto-collect is on: read-only oc commands Devin asks for in this namespace run without asking."
                : "Auto-collect is off: you approve each read-only oc command Devin asks for.");
    }

    @Override
    public Mono<DevinTriage> autoRun(String id, boolean enabled) {
        if (enabled && !properties.commands().shellAllowed()) {
            return Mono.error(new IllegalStateException("Running commands in a shell is switched off on this Mac "
                    + "(triage.devin.commands.shell), so there is nothing for auto-run to run."));
        }
        return withoutAsking(id, enabled, t -> t.withAutoRun(enabled), enabled
                ? "Auto-run is on: other commands Devin asks for run on this Mac without asking, except the ones "
                        + "that always ask."
                : "Auto-run is off: you approve each other command Devin asks for.");
    }

    /**
     * Turns one of the switches that run requests without asking on or off. Turning one on also
     * starts the requests that were waiting only for it. A triage that looks like production has no
     * such switch: there the person approves every request.
     */
    private Mono<DevinTriage> withoutAsking(String id, boolean enabled, UnaryOperator<DevinTriage> change,
            String note) {
        return Mono.fromCallable(() -> {
            DevinTriage triage = require(id);
            if (enabled && triage.guard() != null) {
                throw new IllegalStateException(triage.guard());
            }
            DevinTriage next = update(id, t -> change.apply(t).log(now(), TimelineEntry.STEP, note));
            if (enabled && next.sessionId() != null) {
                next.requests().stream().filter(request -> request.status() == EvidenceRequest.Status.PENDING)
                        .filter(next::runsWithoutAsking)
                        .forEach(request -> startRequest(id, request, "Running " + count(request)
                                + " Devin asked for (" + switchFor(request) + ")."));
            }
            return require(id);
        });
    }

    /** Has each line planned by the kind of command that takes it. Nothing runs here. */
    private EvidenceRequest newRequest(DevinTriage triage, String askedBy, String eventId, List<String> lines) {
        CommandKind.Scope scope = scope(triage);
        List<EvidenceRequest.Command> planned = lines.stream().limit(EvidenceRequest.MAX_COMMANDS)
                .map(line -> relay.plan(line, scope)).toList();
        return new EvidenceRequest("r" + HexFormat.of().formatHex(randomBytes(4)), askedBy, eventId, now(), planned,
                EvidenceRequest.Status.PENDING, null);
    }

    private static CommandKind.Scope scope(DevinTriage triage) {
        return new CommandKind.Scope(triage.request().cluster(), triage.request().repos());
    }

    private static String count(EvidenceRequest request) {
        long allowed = request.commands().stream().filter(EvidenceRequest.Command::allowed).count();
        return allowed + (request.only(EvidenceRequest.Command.OC) ? " read-only command" : " command")
                + (allowed == 1 ? "" : "s");
    }

    /** The switch, or switches, that let a request run without asking, as the timeline names them. */
    private static String switchFor(EvidenceRequest request) {
        if (request.only(EvidenceRequest.Command.OC)) {
            return "auto-collect";
        }
        boolean someOc = request.commands().stream().filter(EvidenceRequest.Command::allowed)
                .anyMatch(command -> EvidenceRequest.Command.OC.equals(command.kind()));
        return someOc ? "auto-collect and auto-run" : "auto-run";
    }

    /** Marks the request as running and does the work in the background. */
    private DevinTriage startRequest(String id, EvidenceRequest request, String note) {
        DevinTriage running = update(id, t -> t.replaceRequest(request.withStatus(EvidenceRequest.Status.RUNNING)
                .withNote(null))
                .moveTo(now(), TriageStage.RUNNING, COLLECTING)
                .log(now(), TimelineEntry.STEP, note));
        String key = id + "/" + request.id();
        Disposable job = Mono.fromCallable(() -> runCommands(id, request.id()))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(answer -> sendAnswer(id, request.id(), answer))
                .doFinally(signal -> requestWork.remove(key))
                .subscribe(ignored -> {
                }, error -> {
                    log.info("request {} of triage {} failed: {}", request.id(), id, error.toString());
                    if (triages.containsKey(id)) {
                        update(id, t -> {
                            EvidenceRequest current = t.request(request.id());
                            return current == null ? t : t.replaceRequest(current.withStatus(
                                    EvidenceRequest.Status.FAILED).withNote(explain(error)))
                                    .log(now(), TimelineEntry.ERROR, "More evidence could not be sent: "
                                            + explain(error));
                        });
                    }
                });
        requestWork.put(key, job);
        return running;
    }

    /** The message that answers a request, and the files behind it. */
    private record Answer(String text, List<EvidenceItem> files, boolean cut) {
    }

    /** Runs the allowed commands one after another. Blocks, so it runs on a worker thread. */
    private Answer runCommands(String id, String requestId) {
        DevinTriage triage = require(id);
        EvidenceRequest request = triage.request(requestId);
        CommandKind.Scope scope = scope(triage);
        Path folder = store.folder(id);
        int ordinal = triage.requests().indexOf(request) + 1;
        List<EvidenceRequest.Command> allowed = request.commands().stream().filter(EvidenceRequest.Command::allowed)
                .toList();
        int share = Math.max(2_000, Math.min(ANSWER_CHARS_PER_COMMAND, ANSWER_CHARS / Math.max(1, allowed.size())));
        boolean readOnly = request.only(EvidenceRequest.Command.OC);
        StringBuilder text = new StringBuilder(allowed.isEmpty()
                ? ("None of the commands you asked for can run on the person's machine; the reason for each is "
                        + "below. " + relay.whatIsAllowed(request)).strip() + " Ask again with commands that can "
                        + "run, or carry on with what you have.\n\n"
                : (EvidenceRequest.DEVIN.equals(request.askedBy()) ? "Here is the output you asked for"
                        : readOnly ? "More output from the cluster, added by the person"
                                : "More output from the person's machine, added by the person")
                        + (readOnly ? " (run read-only on the person's machine;" : " (run on the person's machine;")
                        + " credentials are masked as [redacted]).\n\n");
        List<EvidenceItem> files = new ArrayList<>();
        boolean cut = false;
        int sequence = 0;
        for (EvidenceRequest.Command command : request.commands()) {
            if (!command.allowed()) {
                text.append("Not run: `").append(command.line()).append("`. ").append(command.reason()).append("\n\n");
                continue;
            }
            // each file starts with the command that produced it; a shell command's ends with how it ended
            EvidenceItem item = relay.run(command, scope,
                    new CommandKind.Slot(folder, MORE_PREFIX + ordinal + "-", ++sequence));
            files.add(item);
            String output = readQuietly(folder.resolve(item.name())).strip();
            // of a log the end matters most, and the end of a shell command's output says how it ended
            String shown = InlineEvidence.clip(output, share, item.kind() == EvidenceItem.Kind.LOGS
                    || item.kind() == EvidenceItem.Kind.COMMAND);
            cut |= shown.length() < output.length();
            text.append(InlineEvidence.FENCE).append('\n').append(shown).append('\n').append(InlineEvidence.FENCE)
                    .append("\n\n");
            update(id, t -> {
                EvidenceRequest current = t.request(requestId);
                return t.addEvidence(item).replaceRequest(current.withCommands(current.commands().stream()
                        .map(existing -> existing == command || existing.line().equals(command.line())
                                ? existing.withFile(item.name()).withOk(item.ok()) : existing).toList()));
            });
        }
        return new Answer(text.toString().strip(), files, cut);
    }

    /** Sends the answer; output that had to be cut is also attached in full when uploads work. */
    private Mono<DevinTriage> sendAnswer(String id, String requestId, Answer answer) {
        DevinTriage triage = require(id);
        Path folder = store.folder(id);
        int ordinal = triage.requests().indexOf(triage.request(requestId)) + 1;
        String zipName = "more-evidence-" + ordinal + ".zip";
        boolean attach = answer.cut() && properties.uploadsAllowed() && !DevinTriage.INLINE.equals(triage.delivery());

        Mono<List<String>> attachment = !attach ? Mono.just(List.of())
                : Mono.fromCallable(() -> {
                    long size = zip(folder, zipName, null, answer.files());
                    update(id, t -> t.addEvidence(new EvidenceItem(zipName, EvidenceItem.Kind.BUNDLE,
                            "The full output of the follow-up commands, as uploaded", null, size, true)));
                    return Files.readAllBytes(folder.resolve(zipName));
                }).subscribeOn(Schedulers.boundedElastic())
                        .flatMap(bytes -> devin.upload(zipName, "application/zip", bytes))
                        .publishOn(Schedulers.boundedElastic())
                        .map(uploaded -> {
                            update(id, t -> t.addAttachment(new Attachment(zipName, uploaded.url(), uploaded.bytes())));
                            return List.of(uploaded.url());
                        })
                        // the message still carries the important end of each output
                        .onErrorResume(error -> Mono.just(List.<String>of()));

        return attachment.flatMap(urls -> {
            String text = answer.text() + (urls.isEmpty()
                    ? (answer.cut() ? "\n\nSome output was cut to fit. Ask for a narrower command to see more." : "")
                    : "\n\nSome output was cut to fit; the full output is attached as " + zipName + ".");
            return say(id, triage.sessionId(), text, urls, UnaryOperator.identity());
        }).publishOn(Schedulers.boundedElastic()).map(session -> {
            DevinTriage next = update(id, t -> {
                EvidenceRequest current = t.request(requestId);
                long ran = current.commands().stream().filter(command -> command.file() != null).count();
                String note = ran == 0 ? "Nothing was run. Devin was told why."
                        : "Sent the output of " + ran + (ran == 1 ? " command" : " commands") + " to Devin.";
                return t.withSession(merge(t.session(), session))
                        .replaceRequest(current.withStatus(EvidenceRequest.Status.SENT).withNote(note))
                        .moveTo(now(), TriageStage.RUNNING, ran == 0 ? "Devin is working"
                                : "More evidence sent; Devin is working")
                        .withError(null)
                        .log(now(), TimelineEntry.STEP, note);
            });
            watchAgain(id);
            return next;
        });
    }

    private void watchAgain(String id) {
        failures.remove(id);
        finalPolls.remove(id);
        delays.remove(id);
        schedulePoll(id, properties.poll().first());
    }

    // ── following the session ────────────────────────────────────────────────

    private void schedulePoll(String id, Duration delay) {
        due(id, now().plus(delay));
        Disposable next = Mono.delay(delay)
                .then(Mono.defer(() -> poll(id)))
                .subscribe(nextDelay -> {
                    if (nextDelay != null && !nextDelay.isNegative()) {
                        schedulePoll(id, nextDelay);
                    } else {
                        due(id, null);
                    }
                }, error -> {
                    log.warn("watching triage {} stopped: {}", id, error.toString());
                    due(id, null);
                });
        Disposable previous = work.put(id, next);
        if (previous != null && previous != next) {
            previous.dispose();
        }
    }

    /** Notes when the session is checked next, so the person can see that it is being followed. */
    private void due(String id, Instant at) {
        DevinTriage triage = triages.get(id);
        if (triage == null || triage.sessionId() == null || Objects.equals(triage.watching().nextCheckAt(), at)) {
            return;
        }
        try {
            update(id, t -> t.withWatch(t.watching().due(at)));
        } catch (RuntimeException e) {
            // the note is a courtesy: following the session goes on without it
            log.debug("could not note the next check of triage {}: {}", id, e.toString());
        }
    }

    /** Devin's new messages, and the cursor to read from next time. */
    private record NewMessages(List<DevinMessage> items, String after) {
    }

    /** Checks the session once. Returns when to check again, or a negative duration to stop. */
    Mono<Duration> poll(String id) {
        DevinTriage triage = triages.get(id);
        if (triage == null || triage.sessionId() == null) {
            return Mono.just(Duration.ofSeconds(-1));
        }
        String sessionId = triage.sessionId();
        String after = triage.messagesAfter();
        return devin.getSession(sessionId)
                .flatMap(session -> messagesSince(sessionId, after)
                        // a cursor Devin no longer accepts: read from the start next time. Any other
                        // failure keeps the cursor, and the messages are read on the next check
                        .onErrorResume(error -> Mono.just(new NewMessages(List.of(), error instanceof DevinApiException api
                                && (api.status() == 400 || api.status() == 422) ? null : after)))
                        .publishOn(Schedulers.boundedElastic())
                        .map(messages -> {
                            failures.remove(id);
                            return apply(id, session, messages);
                        }))
                .onErrorResume(DevinApiException.class, error -> Mono.fromCallable(() -> pollFailed(id, error))
                        .subscribeOn(Schedulers.boundedElastic()));
    }

    /**
     * Reads the messages after the stored cursor. The cursor moves past every page that has a
     * successor; the last page has none, so it is read again next time and its messages are told
     * apart by id.
     */
    private Mono<NewMessages> messagesSince(String sessionId, String after) {
        return devin.messages(sessionId, after)
                .expand(page -> page.hasNextPage() && page.endCursor() != null
                        ? devin.messages(sessionId, page.endCursor()) : Mono.empty())
                .take(MAX_MESSAGE_PAGES)
                .collectList()
                .map(pages -> {
                    String cursor = after;
                    List<DevinMessage> items = new ArrayList<>();
                    for (MessagePage page : pages) {
                        items.addAll(page.items());
                        if (page.hasNextPage() && page.endCursor() != null) {
                            cursor = page.endCursor();
                        }
                    }
                    return new NewMessages(items, cursor);
                });
    }

    private Duration apply(String id, DevinSession session, NewMessages messages) {
        DevinTriage before = triages.get(id);
        List<EvidenceRequest> asked = new ArrayList<>();
        DevinTriage after = update(id, t -> {
            DevinTriage next = t.withSession(merge(t.session(), session)).withMessagesAfter(messages.after());
            List<String> seen = new ArrayList<>();
            String latest = t.liveStatus();
            for (DevinMessage message : messages.items()) {
                if (!message.fromDevin() || t.seenEvents().contains(message.eventId())
                        || seen.contains(message.eventId())) {
                    continue;
                }
                seen.add(message.eventId());
                next = next.log(message.createdAt() > 0 ? Instant.ofEpochSecond(message.createdAt()) : now(),
                        TimelineEntry.DEVIN, message.message());
                latest = firstLine(message.message());
                List<String> lines = EvidenceRequestParser.parse(message.message());
                if (!lines.isEmpty()) {
                    if (next.requests().size() >= DevinTriage.MAX_REQUESTS) {
                        next = next.log(now(), TimelineEntry.WARNING, "Devin asked for more evidence again, but this "
                                + "triage already has " + DevinTriage.MAX_REQUESTS + " requests. Answer it in words.");
                    } else {
                        EvidenceRequest request = newRequest(next, EvidenceRequest.DEVIN, message.eventId(), lines);
                        next = next.addRequest(request);
                        asked.add(request);
                    }
                }
            }
            // what Devin says it is doing: its plan from the structured output, read on every check
            DevinProgress progress = DevinProgress.from(next.session().structuredOutput());
            if (progress != null) {
                for (DevinProgress.Step step : progress.startedSince(t.progress())) {
                    next = next.log(now(), TimelineEntry.PROGRESS, step.text());
                }
                next = next.withProgress(progress);
            }
            next = next.markSeen(seen).withLiveStatus(latest)
                    .withWatch(t.watching().checked(now(), !seen.isEmpty() || moved(t.session(), next.session())));
            // a request this app answers by itself is not something the person has to do
            DevinTriage planned = next;
            boolean waitsForPerson = next.requests().stream()
                    .anyMatch(request -> request.status() == EvidenceRequest.Status.PENDING
                            && !(asked.contains(request) && answeredHere(planned, request)));
            SessionStage.Mapped mapped = SessionStage.of(session, t.stage(), waitsForPerson);
            boolean collecting = asked.stream().anyMatch(request -> answeredHere(planned, request))
                    || next.requests().stream()
                            .anyMatch(request -> request.status() == EvidenceRequest.Status.RUNNING);
            if (collecting && (mapped.stage() == TriageStage.NEEDS_YOU || mapped.stage() == TriageStage.DONE)) {
                // Devin is waiting, but for this app, not for the person
                mapped = new SessionStage.Mapped(TriageStage.RUNNING, COLLECTING);
            }
            if (mapped.stage() != t.stage()) {
                next = next.moveTo(now(), mapped.stage(), mapped.note()).log(now(),
                        mapped.stage() == TriageStage.FAILED ? TimelineEntry.ERROR : TimelineEntry.STEP, mapped.note());
                if (mapped.stage() == TriageStage.FAILED) {
                    next = next.withError(mapped.note());
                }
            } else if (!mapped.note().equals(t.stageNote()) && mapped.stage().watched()) {
                next = next.withStageNote(mapped.note());
            }
            for (DevinSession.PullRequest pr : session.pullRequests()) {
                boolean known = t.session() != null && t.session().pullRequests().stream()
                        .anyMatch(existing -> existing.url().equals(pr.url()));
                if (!known) {
                    next = next.log(now(), TimelineEntry.STEP, "Devin opened a pull request: " + pr.url());
                }
            }
            return next;
        });

        for (EvidenceRequest request : asked) {
            if (!request.runnable()) {
                // nothing would run, so there is nothing to approve: Devin is told why, and carries on
                startRequest(id, request, "Devin asked only for commands that are not allowed here. Telling it why.");
            } else if (after.runsWithoutAsking(request)) {
                // the person switched on running without asking for every command in it that would run
                startRequest(id, request, "Running " + count(request) + " Devin asked for (" + switchFor(request)
                        + ").");
            }
        }

        boolean changed = after.timeline().size() != before.timeline().size();
        if (changed) {
            delays.remove(id);
        }
        if (after.stage() == TriageStage.DONE) {
            // the structured answer and pull requests can land just after Devin says it finished
            int done = finalPolls.merge(id, 1, Integer::sum);
            return session.structuredOutput() != null && !session.pullRequests().isEmpty() || done > FINAL_POLLS
                    ? Duration.ofSeconds(-1) : properties.poll().first();
        }
        if (!after.stage().watched()) {
            return Duration.ofSeconds(-1);
        }
        if (after.stage() == TriageStage.NEEDS_YOU && !changed) {
            return properties.poll().max();
        }
        return changed ? properties.poll().first() : grow(id);
    }

    /**
     * The app deals with this request without the person: nothing in it can run, or the switches the
     * person turned on cover every command in it.
     */
    private static boolean answeredHere(DevinTriage triage, EvidenceRequest request) {
        return !request.runnable() || triage.runsWithoutAsking(request);
    }

    private Duration grow(String id) {
        return delays.merge(id, properties.poll().first(), (old, ignored) -> {
            Duration next = Duration.ofMillis((long) (old.toMillis() * 1.5));
            return next.compareTo(properties.poll().max()) > 0 ? properties.poll().max() : next;
        });
    }

    private Duration pollFailed(String id, DevinApiException error) {
        if (error.unauthorized() || error.status() == 404) {
            update(id, t -> t.withError(explain(error)).withWatch(t.watching().failed(explain(error)))
                    .log(now(), TimelineEntry.ERROR,
                            "Stopped watching the session: " + explain(error) + " Press Check again once fixed."));
            return Duration.ofSeconds(-1);
        }
        int count = failures.merge(id, 1, Integer::sum);
        update(id, t -> {
            DevinTriage next = t.withWatch(t.watching().failed(explain(error)));
            return count != properties.poll().maxFailures() ? next
                    : next.log(now(), TimelineEntry.WARNING, "Devin has not answered the last " + count
                            + " checks (" + explain(error) + "). Still trying; the session keeps running in Devin.");
        });
        return properties.poll().max();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Stops every background job, as closing the app would. For tests. */
    void cancelAllForTest() {
        work.keySet().forEach(this::stopWork);
        requestWork.values().forEach(Disposable::dispose);
    }

    /** Applies a change, saves it and tells anyone watching. Changes to one triage never interleave. */
    private DevinTriage update(String id, UnaryOperator<DevinTriage> change) {
        Sinks.Many<DevinTriage> sink = sink(id);
        DevinTriage[] result = new DevinTriage[1];
        triages.compute(id, (key, current) -> {
            if (current == null) {
                throw new IllegalArgumentException("No triage " + id);
            }
            DevinTriage next = change.apply(current).withUpdatedAt(now());
            store.save(next);
            result[0] = next;
            // emitted while the change is held, so watchers see changes in the order they happened;
            // a sink also takes one emission at a time
            synchronized (sink) {
                sink.tryEmitNext(next);
            }
            return next;
        });
        return result[0];
    }

    private Sinks.Many<DevinTriage> sink(String id) {
        return sinks.computeIfAbsent(id, key -> Sinks.many().multicast().directBestEffort());
    }

    private void failed(String id, Throwable error) {
        log.warn("triage {} failed: {}", id, error.toString());
        if (triages.containsKey(id) && triages.get(id).stage() != TriageStage.CANCELLED) {
            update(id, t -> t.fail(now(), explain(error)));
        }
    }

    private void stopWork(String id) {
        Disposable job = work.remove(id);
        if (job != null) {
            job.dispose();
        }
        requestWork.entrySet().removeIf(entry -> {
            if (entry.getKey().startsWith(id + "/")) {
                entry.getValue().dispose();
                return true;
            }
            return false;
        });
    }

    private DevinTriage require(String id) {
        DevinTriage triage = triages.get(id);
        if (triage == null) {
            throw new IllegalArgumentException("No triage " + id);
        }
        return triage;
    }

    private static void validate(DevinTriageRequest request) {
        if (request.issue().isEmpty() && request.images().isEmpty()) {
            throw new IllegalArgumentException("Describe the problem, or attach a screenshot of it.");
        }
        if (request.repos().isEmpty() && !request.cluster().present()) {
            throw new IllegalArgumentException("Name at least one repository or a namespace, so Devin has something "
                    + "to work from.");
        }
        for (RepoTarget repo : request.repos()) {
            if (!repo.repo().matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) {
                throw new IllegalArgumentException("Write repositories as owner/name: \"" + repo.repo() + "\".");
            }
            if (repo.branch() != null && !repo.branch().matches("[A-Za-z0-9._/-]+")) {
                throw new IllegalArgumentException("That branch name is not valid: \"" + repo.branch() + "\".");
            }
        }
        ClusterTarget target = request.cluster();
        if (target.present()) {
            if (!NAMESPACE.matcher(target.namespace()).matches()) {
                throw new IllegalArgumentException("That is not a namespace name: \"" + target.namespace()
                        + "\". Namespaces are lower-case letters, digits and dashes.");
            }
            if (target.context() != null && !CONTEXT.matcher(target.context()).matches()) {
                throw new IllegalArgumentException("That cluster login name is not valid: \"" + target.context() + "\".");
            }
            if (target.since() != null && !SINCE.matcher(target.since()).matches()) {
                throw new IllegalArgumentException("Write how far back logs go as a number and s, m or h, for "
                        + "example 30m or 2h.");
            }
            for (String workload : target.workloads()) {
                if (!WORKLOAD.matcher(workload).matches()) {
                    throw new IllegalArgumentException("\"" + workload + "\" is not a deployment name, kind/name or "
                            + "label selector.");
                }
            }
        }
        if (request.images().size() > MAX_IMAGES) {
            throw new IllegalArgumentException("Attach at most " + MAX_IMAGES + " screenshots.");
        }
    }

    static DevinSession merge(DevinSession previous, DevinSession latest) {
        if (previous == null) {
            return latest;
        }
        return new DevinSession(latest.sessionId() != null ? latest.sessionId() : previous.sessionId(),
                latest.url() != null ? latest.url() : previous.url(),
                latest.title() != null ? latest.title() : previous.title(),
                latest.status() != null ? latest.status() : previous.status(),
                latest.statusDetail(),
                Math.max(latest.acusConsumed(), previous.acusConsumed()),
                latest.pullRequests().isEmpty() ? previous.pullRequests() : latest.pullRequests(),
                latest.structuredOutput() != null ? latest.structuredOutput() : previous.structuredOutput(),
                Math.max(latest.updatedAt(), previous.updatedAt()));
    }

    /** Devin reports something it did not report at the check before. */
    static boolean moved(DevinSession previous, DevinSession latest) {
        return previous == null
                || !Objects.equals(previous.status(), latest.status())
                || !Objects.equals(previous.statusDetail(), latest.statusDetail())
                || previous.acusConsumed() != latest.acusConsumed()
                || previous.updatedAt() != latest.updatedAt()
                || previous.pullRequests().size() != latest.pullRequests().size()
                || !Objects.equals(previous.structuredOutput(), latest.structuredOutput());
    }

    private static String describe(PlaybookInfo playbook) {
        return switch (playbook.source()) {
            case PROVIDED -> "Using your playbook " + playbook.title() + "."
                    + (playbook.note() == null ? "" : " " + playbook.note());
            case GENERATED -> "Generated a playbook for these repositories and saved it in Devin for next time.";
            case REUSED -> "Reusing the playbook generated earlier for these repositories.";
            case INLINE -> playbook.note();
            case NONE -> "No playbook.";
        };
    }

    static String explain(Throwable error) {
        if (error instanceof DevinApiException api) {
            if (api.status() == 401) {
                return "Devin refused the credentials (401). Check the token or client secret.";
            }
            if (api.status() == 403) {
                return "Devin says this account may not do that (403): " + api.getMessage();
            }
            if (api.status() == 0) {
                return "Could not reach Devin: " + api.getMessage();
            }
            return "Devin answered " + api.status() + ": " + api.getMessage();
        }
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private static String firstLine(String text) {
        String line = text == null ? "" : text.strip().lines().findFirst().orElse("");
        return line.length() > 200 ? line.substring(0, 197) + "..." : line;
    }

    private static String contentType(String name) {
        if (name.endsWith(".zip")) {
            return "application/zip";
        }
        if (name.endsWith(".png")) {
            return "image/png";
        }
        if (name.endsWith(".jpg")) {
            return "image/jpeg";
        }
        if (name.endsWith(".gif")) {
            return "image/gif";
        }
        if (name.endsWith(".webp")) {
            return "image/webp";
        }
        return "text/plain";
    }

    private static String kilobytes(long bytes) {
        return bytes < 1024 * 1024 ? Math.max(1, bytes / 1024) + " KB"
                : String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    private static String readQuietly(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            return "(the output could not be read back: " + e.getMessage() + ")";
        }
    }

    private static String host(String url) {
        if (url == null) {
            return null;
        }
        try {
            return URI.create(url).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] randomBytes(int count) {
        byte[] bytes = new byte[count];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static void deleteQuietly(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // a leftover checkout is harmless; it lives under the triage's own folder
                }
            });
        } catch (IOException ignored) {
            // as above
        }
    }

    private Instant now() {
        return clock.instant();
    }
}
