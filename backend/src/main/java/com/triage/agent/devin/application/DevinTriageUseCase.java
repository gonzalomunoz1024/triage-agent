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
import java.time.format.DateTimeFormatter;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.Attachment;
import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinMessage;
import com.triage.agent.devin.domain.DevinSession;
import com.triage.agent.devin.domain.DevinStatus;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.EvidenceBundle;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.ImageInput;
import com.triage.agent.devin.domain.MessagePage;
import com.triage.agent.devin.domain.NewSession;
import com.triage.agent.devin.domain.Playbook;
import com.triage.agent.devin.domain.PlaybookInfo;
import com.triage.agent.devin.domain.PlaybookTemplate;
import com.triage.agent.devin.domain.RepoArchiveName;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.devin.domain.SessionStage;
import com.triage.agent.devin.domain.TimelineEntry;
import com.triage.agent.devin.domain.TriageOutput;
import com.triage.agent.devin.domain.TriagePrompt;
import com.triage.agent.devin.domain.TriageStage;
import com.triage.agent.devin.ports.inbound.DevinTriageInboundPort;
import com.triage.agent.devin.ports.outbound.DevinApiPort;
import com.triage.agent.devin.ports.outbound.RepoSourcePort;
import com.triage.agent.devin.ports.outbound.TriageStorePort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

/**
 * Runs a triage with Devin. Devin works only through its API, in its own machines, and can reach
 * only the repositories synced to its organization (and Artifactory). So this app does the parts
 * that need the user's machine and logins:
 * <ol>
 *   <li>gathers cluster evidence with the read-only oc tool and the user's own login;</li>
 *   <li>fetches each repository Devin cannot see, with the user's own git credentials, and zips it;</li>
 *   <li>uploads the evidence, archives and screenshots as session attachments;</li>
 *   <li>picks the user's playbook, or generates one from the repositories;</li>
 *   <li>starts the session and follows it until Devin finishes, relaying messages both ways.</li>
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
    static final int MAX_MESSAGE_PAGES = 5;
    static final int FINAL_POLLS = 3;

    private final DevinApiPort devin;
    private final RepoSourcePort repos;
    private final TriageStorePort store;
    private final DevinProperties properties;
    private final Clock clock;
    private final EvidenceCollector collector;
    private final RepoPackager packager;
    private final PlaybookResolver playbooks;

    private final Map<String, DevinTriage> triages = new ConcurrentHashMap<>();
    private final Map<String, Sinks.Many<DevinTriage>> sinks = new ConcurrentHashMap<>();
    private final Map<String, Disposable> work = new ConcurrentHashMap<>();
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();
    private final Map<String, Integer> finalPolls = new ConcurrentHashMap<>();

    public DevinTriageUseCase(DevinApiPort devin, RepoSourcePort repos, TriageStorePort store,
            ClusterInboundPort cluster, DevinProperties properties, ObjectMapper mapper, Clock clock) {
        this.devin = devin;
        this.repos = repos;
        this.store = store;
        this.properties = properties;
        this.clock = clock;
        DevinProperties.Evidence limits = properties.evidence();
        this.collector = new EvidenceCollector(cluster, mapper, limits.logTailLines(), limits.maxCommandChars(),
                limits.maxPods());
        this.packager = new RepoPackager(limits.maxFileKilobytes() * 1024L, limits.maxRepoMegabytes() * 1024L * 1024L);
        this.playbooks = new PlaybookResolver(devin, store);
    }

    // ── start-up ─────────────────────────────────────────────────────────────

    @EventListener(ApplicationReadyEvent.class)
    public void resume() {
        for (DevinTriage triage : store.loadAll()) {
            DevinTriage current = triage;
            if (triage.stage() == TriageStage.GATHERING || triage.stage() == TriageStage.UPLOADING) {
                current = triage.fail(now(), "The app was closed while this triage was "
                        + (triage.stage() == TriageStage.GATHERING ? "gathering evidence" : "uploading to Devin")
                        + ". Start it again.");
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
        DevinStatus base = new DevinStatus(properties.configured(), properties.missing(), host(properties.baseUrl()),
                properties.orgId(), properties.oauth().configured() ? "oauth" : properties.token() != null ? "token"
                        : null, null);
        if (!check || !base.configured()) {
            return Mono.just(base);
        }
        return devin.check()
                .thenReturn(new DevinStatus(true, null, base.apiHost(), base.orgId(), base.auth(), true))
                .onErrorResume(error -> Mono.just(new DevinStatus(true, explain(error), base.apiHost(), base.orgId(),
                        base.auth(), false)));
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

    // ── commands ─────────────────────────────────────────────────────────────

    @Override
    public Mono<DevinTriage> start(DevinTriageRequest request) {
        return Mono.fromCallable(() -> {
            validate(request);
            Instant now = now();
            String id = "dt-" + ID_TIME.format(now) + "-" + HexFormat.of().formatHex(randomBytes(3));
            DevinTriage triage = DevinTriage.start(id, now, request.withoutImageData())
                    .log(now, TimelineEntry.STEP, "Started. Gathering evidence on this Mac.");
            triages.put(id, triage);
            store.save(triage);
            Disposable job = gather(id, request)
                    .flatMap(gathered -> gathered.request().reviewBeforeSending()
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
            if (triage.stage() != TriageStage.REVIEW) {
                return Mono.error(new IllegalStateException("This triage is not waiting for review."));
            }
            DevinTriage moving = update(id, t -> t.moveTo(now(), TriageStage.UPLOADING, "Sending to Devin")
                    .log(now(), TimelineEntry.STEP, "Evidence approved; sending it to Devin."));
            work.put(id, send(id).subscribeOn(Schedulers.boundedElastic()).subscribe(ignored -> {
            }, error -> failed(id, error)));
            return Mono.just(moving);
        });
    }

    @Override
    public Mono<DevinTriage> message(String id, String text) {
        return Mono.defer(() -> {
            DevinTriage triage = require(id);
            if (text == null || text.isBlank()) {
                return Mono.error(new IllegalArgumentException("Write a message first."));
            }
            if (triage.sessionId() == null) {
                return Mono.error(new IllegalStateException("There is no Devin session for this triage yet."));
            }
            return devin.sendMessage(triage.sessionId(), text.strip()).map(session -> {
                DevinTriage next = update(id, t -> t.withSession(merge(t.session(), session))
                        .moveTo(now(), TriageStage.RUNNING, "Message sent; Devin is working")
                        .withError(null)
                        .log(now(), TimelineEntry.USER, text.strip()));
                failures.remove(id);
                finalPolls.remove(id);
                schedulePoll(id, properties.poll().first());
                return next;
            }).onErrorMap(DevinApiException.class, error -> new IllegalStateException(explain(error), error));
        });
    }

    @Override
    public Mono<DevinTriage> cancel(String id) {
        return Mono.defer(() -> {
            DevinTriage triage = require(id);
            stopWork(id);
            if (triage.sessionId() == null || triage.stage() == TriageStage.DONE) {
                return Mono.just(update(id, t -> t.moveTo(now(), TriageStage.CANCELLED, "Stopped")
                        .log(now(), TimelineEntry.STEP, "Stopped by you.")));
            }
            return devin.terminate(triage.sessionId())
                    .map(session -> update(id, t -> t.withSession(merge(t.session(), session))
                            .moveTo(now(), TriageStage.CANCELLED, "Stopped; the Devin session was ended")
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

    private record Gathered(DevinTriageRequest request) {
    }

    private Mono<Gathered> gather(String id, DevinTriageRequest request) {
        Path folder = store.folder(id);
        return Mono.fromRunnable(() -> saveImages(id, request.images(), folder))
                .then(collector.collect(request.cluster(), folder, item -> update(id, t -> t.addEvidence(item)
                        .log(now(), item.ok() ? TimelineEntry.STEP : TimelineEntry.WARNING,
                                (item.ok() ? "Collected " : "Command failed, kept its error: ") + item.command()))))
                .flatMap(items -> {
                    if (request.cluster().present() && items.stream().noneMatch(EvidenceItem::ok)) {
                        return Mono.error(new IllegalStateException("None of the oc commands worked, so there is no "
                                + "cluster evidence. Check the namespace and your oc login, then start again."));
                    }
                    return Mono.fromRunnable(() -> bundle(id, folder));
                })
                .then(Flux.fromIterable(request.repos()).filter(repo -> !repo.devinHasAccess())
                        .concatMap(repo -> packRepo(id, repo, folder)).then())
                .then(Mono.fromCallable(() -> new Gathered(request)));
    }

    private void saveImages(String id, List<ImageInput> images, Path folder) {
        int index = 0;
        for (ImageInput image : images.stream().limit(MAX_IMAGES).toList()) {
            index++;
            Decoded decoded = decode(image.dataUrl());
            if (decoded == null) {
                update(id, t -> t.log(now(), TimelineEntry.WARNING, "Skipped an attachment that is not an image: "
                        + image.name()));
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

    /** Zips the cluster evidence with a manifest that says what each file is. */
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
        var cluster = triage.request().cluster();
        if (cluster.context() != null) {
            manifest.append("- oc context: ").append(cluster.context()).append('\n');
        }
        manifest.append("- namespace: ").append(cluster.namespace()).append('\n');
        if (cluster.workload() != null) {
            manifest.append("- workload: ").append(cluster.workload()).append('\n');
        }
        manifest.append("\n| File | What it is | Command | Worked |\n| --- | --- | --- | --- |\n");
        for (EvidenceItem item : files) {
            manifest.append("| ").append(item.name()).append(" | ").append(item.description().replace("|", "/"))
                    .append(" | `").append(item.command() == null ? "" : item.command().replace("|", "/"))
                    .append("` | ").append(item.ok() ? "yes" : "no, the file holds the error").append(" |\n");
        }
        Path manifestFile = folder.resolve(EvidenceBundle.MANIFEST);
        Path zipFile = folder.resolve(EvidenceBundle.NAME);
        try {
            Files.writeString(manifestFile, manifest.toString());
            try (OutputStream out = Files.newOutputStream(zipFile); ZipOutputStream zip = new ZipOutputStream(out)) {
                zip.putNextEntry(new ZipEntry(EvidenceBundle.MANIFEST));
                zip.write(manifest.toString().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                for (EvidenceItem item : files) {
                    zip.putNextEntry(new ZipEntry(item.name()));
                    zip.write(Files.readAllBytes(folder.resolve(item.name())));
                    zip.closeEntry();
                }
            }
            long manifestBytes = Files.size(manifestFile);
            update(id, t -> t.addEvidence(new EvidenceItem(EvidenceBundle.MANIFEST, EvidenceItem.Kind.MANIFEST,
                    "What each evidence file is (also inside " + EvidenceBundle.NAME + ")", null, manifestBytes, true)));
        } catch (IOException e) {
            throw new IllegalStateException("Could not write the evidence bundle: " + e.getMessage(), e);
        }
    }

    private Mono<Void> packRepo(String id, RepoTarget repo, Path folder) {
        Path work = folder.resolve("checkouts");
        String archiveName = RepoArchiveName.of(repo);
        return Mono.fromRunnable(() -> update(id, t -> t.log(now(), TimelineEntry.STEP, "Devin cannot see "
                + repo.repo() + ", so fetching " + repo.describeBranch() + " on this Mac to upload it.")))
                .then(Mono.fromCallable(() -> Files.createDirectories(work)))
                .flatMap(dir -> repos.checkout(repo, dir))
                .flatMap(checkout -> Mono.fromCallable(() -> packager.pack(checkout, repo.shortName(),
                        folder.resolve(archiveName))).subscribeOn(Schedulers.boundedElastic()))
                .doOnNext(result -> update(id, t -> t.addEvidence(new EvidenceItem(archiveName,
                        EvidenceItem.Kind.REPOSITORY, "Contents of " + repo.repo() + " (" + repo.describeBranch()
                                + "): " + result.files() + " files, " + result.skipped() + " left out, "
                                + result.redactedFiles() + " with credentials masked", null, result.bytes(), true))
                        .log(now(), TimelineEntry.STEP, "Packaged " + repo.repo() + " (" + result.files() + " files, "
                                + kilobytes(result.bytes()) + ").")))
                .doFinally(signal -> deleteQuietly(work))
                .then()
                .onErrorResume(error -> {
                    String reason = explain(error);
                    update(id, t -> t.log(now(), TimelineEntry.WARNING, "Could not package " + repo.repo() + ": "
                            + reason + " Devin will be told it is missing."));
                    return Mono.empty();
                });
    }

    // ── sending ──────────────────────────────────────────────────────────────

    private Mono<DevinTriage> send(String id) {
        if (!properties.configured()) {
            return Mono.error(new IllegalStateException("Devin is not set up yet. " + properties.missing()));
        }
        Path folder = store.folder(id);
        return Mono.fromCallable(() -> update(id, t -> t.moveTo(now(), TriageStage.UPLOADING,
                "Uploading evidence to Devin")))
                .flatMapMany(triage -> Flux.fromIterable(uploads(triage)))
                .concatMap(item -> upload(id, folder, item))
                .collectList()
                .flatMap(attachments -> {
                    DevinTriage triage = update(id, t -> t.withAttachments(attachments));
                    return playbooks.resolve(triage.request().playbook(), triage.request().repos())
                            .map(playbook -> update(id, t -> t.withPlaybook(playbook)
                                    .log(now(), playbook.note() != null ? TimelineEntry.WARNING : TimelineEntry.STEP,
                                            describe(playbook))));
                })
                .flatMap(triage -> devin.createSession(newSession(triage)))
                .map(session -> {
                    DevinTriage next = update(id, t -> t.withSession(session)
                            .moveTo(now(), TriageStage.STARTING, "Devin is starting a machine")
                            .log(now(), TimelineEntry.STEP, "Devin session started: " + session.url()));
                    schedulePoll(id, properties.poll().first());
                    return next;
                });
    }

    /** The evidence bundle, each repository archive and each screenshot; the loose evidence files are inside the bundle. */
    private static List<EvidenceItem> uploads(DevinTriage triage) {
        List<EvidenceItem> list = new ArrayList<>();
        boolean bundled = triage.evidence().stream().anyMatch(item -> item.kind() == EvidenceItem.Kind.MANIFEST);
        if (bundled) {
            list.add(new EvidenceItem(EvidenceBundle.NAME, EvidenceItem.Kind.CLUSTER, "cluster evidence", null, 0, true));
        }
        triage.evidence().stream()
                .filter(item -> item.kind() == EvidenceItem.Kind.REPOSITORY || item.kind() == EvidenceItem.Kind.IMAGE)
                .forEach(list::add);
        return list;
    }

    private Mono<Attachment> upload(String id, Path folder, EvidenceItem item) {
        return Mono.fromCallable(() -> Files.readAllBytes(folder.resolve(item.name())))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(bytes -> devin.upload(item.name(), contentType(item.name()), bytes)
                        .map(uploaded -> new Attachment(item.name(), uploaded.url(), bytes.length)))
                .doOnNext(attachment -> update(id, t -> t.log(now(), TimelineEntry.STEP, "Uploaded " + item.name()
                        + " (" + kilobytes(attachment.bytes()) + ").")));
    }

    private NewSession newSession(DevinTriage triage) {
        DevinTriageRequest request = triage.request();
        PlaybookInfo playbook = triage.playbook();
        String prompt = TriagePrompt.build(request, triage.evidence(), triage.attachments(),
                playbook.source() == PlaybookInfo.Source.INLINE ? playbook.body() : null);
        List<String> repoNames = request.repos().stream().filter(RepoTarget::devinHasAccess).map(RepoTarget::repo)
                .distinct().toList();
        Integer acuLimit = request.maxAcuLimit() != null && request.maxAcuLimit() > 0 ? request.maxAcuLimit()
                : properties.maxAcuLimit() > 0 ? Integer.valueOf(properties.maxAcuLimit()) : null;
        List<String> tags = new ArrayList<>(properties.tags());
        tags.add(triage.id());
        return new NewSession(prompt, repoNames.isEmpty() ? null : repoNames, TriagePrompt.title(request), tags,
                acuLimit, playbook.playbookId(),
                triage.attachments().stream().map(Attachment::url).toList(), TriageOutput.SCHEMA);
    }

    // ── following the session ────────────────────────────────────────────────

    private void schedulePoll(String id, Duration delay) {
        Disposable next = Mono.delay(delay)
                .then(Mono.defer(() -> poll(id)))
                .subscribe(nextDelay -> {
                    if (nextDelay != null && !nextDelay.isNegative()) {
                        schedulePoll(id, nextDelay);
                    }
                }, error -> log.warn("watching triage {} stopped: {}", id, error.toString()));
        Disposable previous = work.put(id, next);
        if (previous != null && previous != next) {
            previous.dispose();
        }
    }

    /** Checks the session once. Returns when to check again, or a negative duration to stop. */
    Mono<Duration> poll(String id) {
        DevinTriage triage = triages.get(id);
        if (triage == null || triage.sessionId() == null) {
            return Mono.just(Duration.ofSeconds(-1));
        }
        String sessionId = triage.sessionId();
        return devin.getSession(sessionId)
                .flatMap(session -> allMessages(sessionId).onErrorReturn(List.of()).map(messages -> {
                    failures.remove(id);
                    return apply(id, session, messages);
                }))
                .onErrorResume(DevinApiException.class, error -> Mono.just(pollFailed(id, error)));
    }

    private Mono<List<DevinMessage>> allMessages(String sessionId) {
        return devin.messages(sessionId, null)
                .expand(page -> page.hasNextPage() && page.endCursor() != null
                        ? devin.messages(sessionId, page.endCursor()) : Mono.empty())
                .take(MAX_MESSAGE_PAGES)
                .flatMapIterable(MessagePage::items)
                .collectList();
    }

    private Duration apply(String id, DevinSession session, List<DevinMessage> messages) {
        DevinTriage before = triages.get(id);
        SessionStage.Mapped mapped = SessionStage.of(session, before.stage());
        DevinTriage after = update(id, t -> {
            DevinTriage next = t.withSession(merge(t.session(), session));
            List<String> seen = new ArrayList<>();
            String latest = t.liveStatus();
            for (DevinMessage message : messages) {
                if (!message.fromDevin() || t.seenEvents().contains(message.eventId())) {
                    continue;
                }
                seen.add(message.eventId());
                next = next.log(message.createdAt() > 0 ? Instant.ofEpochSecond(message.createdAt()) : now(),
                        TimelineEntry.DEVIN, message.message());
                latest = firstLine(message.message());
            }
            next = next.markSeen(seen).withLiveStatus(latest);
            if (mapped.stage() != t.stage()) {
                next = next.moveTo(now(), mapped.stage(), mapped.note()).log(now(),
                        mapped.stage() == TriageStage.FAILED ? TimelineEntry.ERROR : TimelineEntry.STEP, mapped.note());
                if (mapped.stage() == TriageStage.FAILED) {
                    next = next.withError(mapped.note());
                }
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
        if (after.stage() == TriageStage.NEEDS_YOU) {
            return properties.poll().max();
        }
        return changed ? properties.poll().first() : grow(id);
    }

    private final Map<String, Duration> delays = new ConcurrentHashMap<>();

    private Duration grow(String id) {
        return delays.merge(id, properties.poll().first(), (old, ignored) -> {
            Duration next = Duration.ofMillis((long) (old.toMillis() * 1.5));
            return next.compareTo(properties.poll().max()) > 0 ? properties.poll().max() : next;
        });
    }

    private Duration pollFailed(String id, DevinApiException error) {
        if (error.unauthorized() || error.status() == 404) {
            update(id, t -> t.withError(explain(error)).log(now(), TimelineEntry.ERROR,
                    "Stopped watching the session: " + explain(error) + " Press Check again once fixed."));
            return Duration.ofSeconds(-1);
        }
        int count = failures.merge(id, 1, Integer::sum);
        if (count == properties.poll().maxFailures()) {
            update(id, t -> t.log(now(), TimelineEntry.WARNING, "Devin has not answered the last " + count
                    + " checks (" + explain(error) + "). Still trying; the session keeps running in Devin."));
        }
        return properties.poll().max();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** Stops every background job, as closing the app would. For tests. */
    void cancelAllForTest() {
        work.keySet().forEach(this::stopWork);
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
                latest.structuredOutput() != null ? latest.structuredOutput() : previous.structuredOutput());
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
