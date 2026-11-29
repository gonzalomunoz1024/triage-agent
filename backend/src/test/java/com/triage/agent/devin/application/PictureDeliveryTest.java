package com.triage.agent.devin.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.triage.agent.cluster.application.ClusterUseCase;
import com.triage.agent.cluster.domain.OcResult;
import com.triage.agent.cluster.ports.outbound.OcCliPort;
import com.triage.agent.deploy.domain.DeployEnvironment;
import com.triage.agent.deploy.domain.DeployScope;
import com.triage.agent.deploy.ports.inbound.DeployScopeInboundPort;
import com.triage.agent.devin.adapters.outbound.FileTriageStoreAdapter;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.Attachment;
import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.ImageInput;
import com.triage.agent.devin.domain.NewSession;
import com.triage.agent.devin.domain.PlaybookChoice;
import com.triage.agent.devin.domain.RepoArchiveName;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.devin.domain.TimelineEntry;
import com.triage.agent.devin.domain.TriagePrompt;
import com.triage.agent.devin.domain.TriageStage;
import com.triage.agent.devin.ports.outbound.RepoSourcePort;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import reactor.core.publisher.Mono;

/** A picture on a connection that refuses uploads over some size: it goes as a smaller copy, or not at all. */
class PictureDeliveryTest {

    private static final RepoTarget CODE = new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null);
    /** Devin cannot see this one, so its files are packaged on this Mac and uploaded. */
    private static final RepoTarget DEPLOY = new RepoTarget("acme/checkout-cd", "release", RepoTarget.Role.DEPLOY,
            false, null);
    /** What the connection of these tests takes; the picture is several times as large. */
    private static final int LIMIT = 150_000;
    /** A limit under which no copy of the picture gets through. */
    private static final int NOTHING_FITS = 2_000;
    private static byte[] picture;

    @TempDir
    Path home;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private FakeDevin devin;
    private FileTriageStoreAdapter store;
    private Path workspaceDir;
    private Path deployRepo;
    private final List<DevinTriageUseCase> created = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void makeThePicture() throws IOException {
        PictureShrinkerTest.Pictures.withoutAScreen();
        picture =PictureShrinkerTest.Pictures.noisyPng(600, 400);
        assertThat(picture.length).isBetween(4 * LIMIT, 1024 * 1024);
    }

    @BeforeEach
    void setUp() throws IOException {
        devin = new FakeDevin();
        store = new FileTriageStoreAdapter(home.toString(), mapper);
        workspaceDir = Files.createDirectories(home.resolve("workspace"));
        deployRepo = Files.createDirectories(workspaceDir.resolve("checkout-cd"));
        Files.writeString(deployRepo.resolve("values.yaml"),
                "namespace: checkout\nenv:\n  PRICING_URL: http://pricing:8081\n");
    }

    /** Stops watching sessions that a test left running, so nothing writes while the folder is removed. */
    @AfterEach
    void stopBackgroundWork() throws InterruptedException {
        created.forEach(DevinTriageUseCase::cancelAllForTest);
        Thread.sleep(60);
    }

    // ── with the triage ──────────────────────────────────────────────────────

    @Test
    void aPictureTheConnectionRefusesForItsSizeGoesAsASmallerCopy() throws IOException {
        devin.maxUploadBytes = LIMIT;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture)), DEPLOY)).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        // the picture as it is, then smaller copies, one upload each, until one gets through
        List<FakeDevin.UploadTry> tries = triesOf("screenshot-1");
        assertThat(tries.get(0)).isEqualTo(new FakeDevin.UploadTry("screenshot-1.png", "image/png", picture.length));
        assertThat(tries.size()).isBetween(2, 7);
        assertThat(tries.subList(1, tries.size())).allSatisfy(next -> {
            assertThat(next.name()).isEqualTo("screenshot-1-small.jpg");
            assertThat(next.contentType()).isEqualTo("image/jpeg");
        });
        assertThat(tries.subList(0, tries.size() - 1)).allSatisfy(refused -> assertThat(refused.bytes())
                .isGreaterThan(LIMIT));
        FakeDevin.UploadTry sent = tries.get(tries.size() - 1);
        // and that one is not far under what this connection takes, so that it can still be read
        assertThat(sent.bytes()).isBetween(LIMIT / 3, LIMIT);
        assertThat(devin.uploads).containsExactlyInAnyOrder(RepoArchiveName.of(DEPLOY), "screenshot-1-small.jpg");

        // it counts as the person's picture, sent; Devin has it under the copy's name
        assertThat(done.attached("screenshot-1.png")).isTrue();
        assertThat(done.attachments()).contains(new Attachment("screenshot-1.png",
                "https://files.example/screenshot-1-small.jpg", sent.bytes(), "screenshot-1-small.jpg"));
        assertThat(done.attachments()).filteredOn(attachment -> !attachment.name().equals("screenshot-1.png"))
                .isNotEmpty().allSatisfy(attachment -> assertThat(attachment.sentAs()).isNull());
        NewSession session = devin.sessions.get(0);
        assertThat(session.attachmentUrls()).containsExactlyInAnyOrder(
                "https://files.example/" + RepoArchiveName.of(DEPLOY), "https://files.example/screenshot-1-small.jpg");
        assertThat(session.prompt()).contains("- screenshot-1-small.jpg: Screenshot from the user (error.png) (a "
                + "smaller copy of the person's screenshot; small text may be hard to read, ask if you need a "
                + "detail)\n").doesNotContain("- screenshot-1.png", "Pictures you do not have");

        assertThat(done.timeline()).anySatisfy(entry -> {
            assertThat(entry.kind()).isEqualTo(TimelineEntry.STEP);
            assertThat(entry.text()).isEqualTo("screenshot-1.png was too large for this connection (413 at "
                    + kilobytes(picture.length) + "), so a smaller copy was sent instead (" + kilobytes(sent.bytes())
                    + ").");
        });
        assertThat(done.timeline()).noneSatisfy(entry -> assertThat(entry.kind()).isEqualTo(TimelineEntry.WARNING));
        assertThat(done.timeline()).noneSatisfy(entry -> assertThat(entry.text()).contains("Uploaded screenshot-1"));
        assertThat(done.delivery()).isEqualTo(DevinTriage.ATTACHED);

        // on this Mac the picture is as the person gave it, and the copy lies next to it
        Path folder = store.folder(started.id());
        assertThat(Files.readAllBytes(folder.resolve("screenshot-1.png"))).isEqualTo(picture);
        assertThat(Files.size(folder.resolve("screenshot-1-small.jpg"))).isEqualTo(sent.bytes());
        assertThat(Arrays.copyOf(Files.readAllBytes(folder.resolve("screenshot-1-small.jpg")), 3))
                .as("the copy is a JPEG").isEqualTo(new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
        assertThat(useCase.evidenceFile(started.id(), "screenshot-1.png").block()).exists();
        assertThat(done.evidence()).extracting(EvidenceItem::name).contains("screenshot-1.png")
                .doesNotContain("screenshot-1-small.jpg");

        // the saved triage reads back the same, and a file that went as it is, is saved as it always was
        DevinTriage saved = new FileTriageStoreAdapter(home.toString(), mapper).loadAll().stream()
                .filter(triage -> triage.id().equals(started.id())).findFirst().orElseThrow();
        assertThat(saved.attachments()).isEqualTo(done.attachments());
        assertThat(Files.readString(folder.resolve("triage.json")).split("\"sentAs\"", -1)).hasSize(2);
    }

    @Test
    void aPictureThatGetsThroughAtNoSizeIsLeftOutAndTheTriageStillStarts() {
        devin.maxUploadBytes = NOTHING_FITS;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture)))).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        // every size down to the floor was tried, each once
        List<FakeDevin.UploadTry> tries = triesOf("screenshot-1");
        assertThat(tries.size()).isBetween(2, 8);
        for (int i = 1; i < tries.size(); i++) {
            assertThat(tries.get(i).bytes()).isLessThan(tries.get(i - 1).bytes());
        }
        FakeDevin.UploadTry smallest = tries.get(tries.size() - 1);
        assertThat((long) smallest.bytes()).isLessThanOrEqualTo(DevinTriageUseCase.SMALLEST_PICTURE_BYTES);
        assertThat(devin.uploads).isEmpty();
        assertThat(done.attachments()).isEmpty();

        // one warning, with the reason; nothing about a setting that is for archives
        assertThat(done.timeline()).filteredOn(entry -> entry.kind().equals(TimelineEntry.WARNING))
                .extracting(TimelineEntry::text).containsExactly("screenshot-1.png could not be sent: this connection "
                        + "refuses uploads even at " + kilobytes(smallest.bytes()) + " (413). Devin will be told it "
                        + "does not have the picture.");
        assertThat(done.timeline()).noneSatisfy(entry -> assertThat(entry.text()).contains("max-upload-megabytes"));

        // the triage starts without it, and Devin is told
        assertThat(devin.sessions).hasSize(1);
        assertThat(devin.sessions.get(0).attachmentUrls()).isEmpty();
        assertThat(devin.sessions.get(0).prompt()).contains("## Pictures you do not have\nThe person attached a "
                + "screenshot (screenshot-1.png), but this connection could not carry it. Do not look for it.")
                .doesNotContain("## Attachments");
        assertThat(done.delivery()).isEqualTo(DevinTriage.ATTACHED);
        assertThat(devin.sent).isEmpty();
        // the copies nobody took are not kept
        assertThat(store.folder(started.id()).resolve("screenshot-1.png")).exists();
        assertThat(store.folder(started.id()).resolve("screenshot-1-small.jpg")).doesNotExist();
    }

    @Test
    void aPictureThatCannotBeMadeSmallerIsLeftOutWithThatReason() {
        devin.maxUploadBytes = NOTHING_FITS;
        // WebP is not a format the JDK reads
        byte[] webp = Arrays.copyOf("RIFF\u0010\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1), 100_000);
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("page.webp", "webp", webp)))).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.uploadTries).containsExactly(new FakeDevin.UploadTry("screenshot-1.webp", "image/webp",
                100_000));
        assertThat(done.attachments()).isEmpty();
        assertThat(done.timeline()).filteredOn(entry -> entry.kind().equals(TimelineEntry.WARNING))
                .extracting(TimelineEntry::text).containsExactly("screenshot-1.webp is too large for this connection "
                        + "(413 at 97 KB) and could not be made smaller, so it was not sent. Devin will be told it "
                        + "does not have the picture.");
        assertThat(devin.sessions).hasSize(1);
        assertThat(devin.sessions.get(0).prompt()).contains("The person attached a screenshot (screenshot-1.webp), "
                + "but this connection could not carry it.");
    }

    @Test
    void anArchiveThatIsTooLargeStillGoesAsTextWhileThePictureGoesAsASmallerCopy() {
        // this connection refuses every archive, whatever its size
        devin = new FakeDevin() {
            @Override
            public Mono<Attachment> upload(String fileName, String contentType, byte[] content) {
                if (fileName.endsWith(".zip")) {
                    uploadTries.add(new UploadTry(fileName, contentType, content.length));
                    return Mono.error(new DevinApiException(413, "Request Entity Too Large"));
                }
                return super.upload(fileName, contentType, content);
            }
        };
        devin.maxUploadBytes = LIMIT;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture)), DEPLOY)).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        // the archive: tried once, never made smaller, and the advice that is right for it
        String archive = RepoArchiveName.of(DEPLOY);
        assertThat(triesOf("repo-")).hasSize(1);
        long archiveBytes = done.evidence().stream().filter(item -> item.name().equals(archive)).findFirst()
                .orElseThrow().bytes();
        assertThat(done.timeline()).filteredOn(entry -> entry.kind().equals(TimelineEntry.WARNING))
                .extracting(TimelineEntry::text).containsExactly(archive + " is too large for this connection (413 "
                        + "at " + kilobytes(archiveBytes) + "). It is sent as text instead, as far as it fits.");
        assertThat(done.delivery()).isEqualTo(DevinTriage.INLINE);
        assertThat(String.join("\n", devin.sent)).contains("PRICING_URL").doesNotContain("screenshot-1");

        // the picture still reaches Devin as a file
        assertThat(devin.uploads).containsExactly("screenshot-1-small.jpg");
        assertThat(done.attachments()).extracting(Attachment::name, Attachment::sentAs)
                .containsExactly(tuple("screenshot-1.png", "screenshot-1-small.jpg"));
        NewSession session = devin.sessions.get(0);
        assertThat(session.attachmentUrls()).containsExactly("https://files.example/screenshot-1-small.jpg");
        assertThat(session.prompt()).contains("- screenshot-1-small.jpg: Screenshot from the user")
                .doesNotContain("Pictures you do not have");
    }

    @Test
    void aFileRefusedForAReasonOfItsOwnDoesNotStopThePicture() {
        // this connection takes pictures but no archives, for their type
        devin = new FakeDevin() {
            @Override
            public Mono<Attachment> upload(String fileName, String contentType, byte[] content) {
                if (fileName.endsWith(".zip")) {
                    uploadTries.add(new UploadTry(fileName, contentType, content.length));
                    return Mono.error(new DevinApiException(415, "Unsupported Media Type"));
                }
                return super.upload(fileName, contentType, content);
            }
        };
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture)), DEPLOY)).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        String archive = RepoArchiveName.of(DEPLOY);
        assertThat(done.timeline()).filteredOn(entry -> entry.kind().equals(TimelineEntry.WARNING))
                .extracting(TimelineEntry::text).containsExactly("The upload of " + archive + " was refused (Devin "
                        + "answered 415: Unsupported Media Type). It is sent as text instead, as far as it fits.");
        // the archive follows as text, and the picture is still tried and gets through as it is
        assertThat(String.join("\n", devin.sent)).contains("PRICING_URL");
        assertThat(devin.uploads).containsExactly("screenshot-1.png");
        assertThat(devin.sessions.get(0).attachmentUrls()).containsExactly("https://files.example/screenshot-1.png");
        assertThat(devin.sessions.get(0).prompt()).contains("- screenshot-1.png: Screenshot from the user")
                .doesNotContain("Pictures you do not have");
    }

    @Test
    void aPictureRefusedForAReasonOfItsOwnIsLeftOutOnceAndTheRestStillGoes() {
        devin = new FakeDevin() {
            @Override
            public Mono<Attachment> upload(String fileName, String contentType, byte[] content) {
                if (contentType.startsWith("image/")) {
                    uploadTries.add(new UploadTry(fileName, contentType, content.length));
                    return Mono.error(new DevinApiException(415, "Unsupported Media Type"));
                }
                return super.upload(fileName, contentType, content);
            }
        };
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture)), DEPLOY)).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        // said once, with the connection's own words; a refusal for its type is not tried at smaller sizes
        assertThat(triesOf("screenshot-1")).hasSize(1);
        assertThat(done.timeline()).filteredOn(entry -> entry.kind().equals(TimelineEntry.WARNING))
                .extracting(TimelineEntry::text).containsExactly("The upload of screenshot-1.png was refused (Devin "
                        + "answered 415: Unsupported Media Type). Devin will be told it does not have the picture.");
        assertThat(devin.uploads).containsExactly(RepoArchiveName.of(DEPLOY));
        assertThat(done.delivery()).isEqualTo(DevinTriage.ATTACHED);
        assertThat(devin.sessions.get(0).prompt()).contains("## Pictures you do not have", "screenshot-1.png");
    }

    @Test
    void aConnectionThatClosesOnALargeUploadIsReadAsALimitOnSize() {
        // some gateways close the connection on a body they find too large instead of answering 413
        devin = new FakeDevin() {
            @Override
            public Mono<Attachment> upload(String fileName, String contentType, byte[] content) {
                if (content.length > LIMIT) {
                    uploadTries.add(new UploadTry(fileName, contentType, content.length));
                    return Mono.error(new DevinApiException(0, "Connection reset",
                            new java.net.SocketException("Connection reset")));
                }
                return super.upload(fileName, contentType, content);
            }
        };
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture)))).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.uploads).containsExactly("screenshot-1-small.jpg");
        Attachment sent = done.attachments().get(0);
        assertThat(sent.sentAs()).isEqualTo("screenshot-1-small.jpg");
        assertThat(done.timeline()).anySatisfy(entry -> assertThat(entry.text()).isEqualTo("screenshot-1.png was too "
                + "large for this connection (connection closed at " + kilobytes(picture.length) + "), so a smaller "
                + "copy was sent instead (" + kilobytes(sent.bytes()) + ")."));
        assertThat(done.timeline()).noneSatisfy(entry -> assertThat(entry.kind()).isEqualTo(TimelineEntry.WARNING));
    }

    @Test
    void whatCountsAsAConnectionClosedOnUs() {
        assertThat(new DevinApiException(0, "x", new java.net.SocketException("Connection reset")).cutOff()).isTrue();
        assertThat(new DevinApiException(0, "x", new RuntimeException(new IOException("Broken pipe"))).cutOff())
                .isTrue();
        // not reaching the server at all, a timeout and an answer are something else
        assertThat(new DevinApiException(0, "x", new java.net.ConnectException("Connection refused")).cutOff())
                .isFalse();
        assertThat(new DevinApiException(0, "x", new java.net.UnknownHostException("devin.example")).cutOff())
                .isFalse();
        assertThat(new DevinApiException(0, "no answer within 30 seconds",
                new java.util.concurrent.TimeoutException()).cutOff()).isFalse();
        assertThat(new DevinApiException(0, "Devin is not set up.").cutOff()).isFalse();
        assertThat(new DevinApiException(413, "Request Entity Too Large",
                new IOException("Connection reset")).cutOff()).isFalse();
    }

    @Test
    void anotherFailureWhileSendingASmallerCopyFailsTheSendAndItCanBeSentAgain() {
        AtomicBoolean unavailable = new AtomicBoolean(true);
        devin = new FakeDevin() {
            @Override
            public Mono<Attachment> upload(String fileName, String contentType, byte[] content) {
                if (fileName.endsWith("-small.jpg") && unavailable.getAndSet(false)) {
                    uploadTries.add(new UploadTry(fileName, contentType, content.length));
                    return Mono.error(new DevinApiException(503, "upstream unavailable"));
                }
                return super.upload(fileName, contentType, content);
            }
        };
        devin.maxUploadBytes = LIMIT;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture)))).block();
        DevinTriage failed = await(useCase, started.id(), t -> t.stage() == TriageStage.FAILED);

        // only a 413 moves on to a smaller copy
        assertThat(failed.error()).contains("503");
        assertThat(devin.uploadTries).hasSize(2);
        assertThat(failed.attachments()).isEmpty();
        assertThat(devin.sessions).isEmpty();

        useCase.launch(started.id()).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(done.attachments()).extracting(Attachment::sentAs).containsExactly("screenshot-1-small.jpg");
        assertThat(devin.uploads).containsExactly("screenshot-1-small.jpg");
    }

    @Test
    void aPictureTheConnectionTakesGoesAsItIs() {
        devin.maxUploadBytes = 2 * picture.length;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture)))).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.uploadTries).containsExactly(new FakeDevin.UploadTry("screenshot-1.png", "image/png",
                picture.length));
        assertThat(done.attachments()).containsExactly(new Attachment("screenshot-1.png",
                "https://files.example/screenshot-1.png", picture.length));
        assertThat(done.timeline()).anySatisfy(entry -> assertThat(entry.text()).isEqualTo("Uploaded screenshot-1.png ("
                + kilobytes(picture.length) + ")."));
        assertThat(devin.sessions.get(0).prompt())
                .contains("- screenshot-1.png: Screenshot from the user (error.png)\n");
        assertThat(store.folder(started.id()).resolve("screenshot-1-small.jpg")).doesNotExist();
    }

    // ── with a message ───────────────────────────────────────────────────────

    @Test
    void aPictureSentWithAMessageGoesAsASmallerCopyToo() {
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = waitingForThePerson(useCase);
        devin.maxUploadBytes = LIMIT;

        DevinTriage sent = useCase.message(started.id(), "This is what the page shows now",
                List.of(image("After the fix.png", "png", picture))).block();

        List<FakeDevin.UploadTry> tries = triesOf("screenshot-1");
        assertThat(tries.get(0).name()).isEqualTo("screenshot-1.png");
        FakeDevin.UploadTry copy = tries.get(tries.size() - 1);
        assertThat(copy.name()).isEqualTo("screenshot-1-small.jpg");
        assertThat(copy.bytes()).isLessThanOrEqualTo(LIMIT);
        // the message goes with the copy
        assertThat(devin.sentWithFiles.get(devin.sentWithFiles.size() - 1)).isEqualTo(new FakeDevin.Sent(
                "This is what the page shows now", List.of("https://files.example/screenshot-1-small.jpg")));
        assertThat(sent.attachments()).containsExactly(new Attachment("screenshot-1.png",
                "https://files.example/screenshot-1-small.jpg", copy.bytes(), "screenshot-1-small.jpg"));
        // in the chat the message keeps the picture as the person gave it
        assertThat(sent.timeline()).anySatisfy(entry -> {
            assertThat(entry.kind()).isEqualTo(TimelineEntry.USER);
            assertThat(entry.files()).containsExactly("screenshot-1.png");
        });
        assertThat(sent.timeline()).anySatisfy(entry -> {
            assertThat(entry.kind()).isEqualTo(TimelineEntry.STEP);
            assertThat(entry.text()).isEqualTo("screenshot-1.png was too large for this connection (413 at "
                    + kilobytes(picture.length) + "), so a smaller copy was sent instead (" + kilobytes(copy.bytes())
                    + ").");
        });
    }

    @Test
    void aMessageWhosePictureGetsThroughAtNoSizeIsNotSent() {
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = waitingForThePerson(useCase);
        int sentBefore = devin.sent.size();
        devin.maxUploadBytes = NOTHING_FITS;

        assertThatThrownBy(() -> useCase.message(started.id(), "look", List.of(image("After the fix.png", "png",
                picture))).block())
                .isInstanceOf(IllegalStateException.class)
                .satisfies(error -> assertThat(error.getMessage()).isEqualTo("After the fix.png is too large for this "
                        + "connection even when made smaller (413 at "
                        + kilobytes(devin.uploadTries.get(devin.uploadTries.size() - 1).bytes())
                        + "). The message was not sent. Send it again without the picture."));

        assertThat(triesOf("screenshot-1").size()).isBetween(2, 8);
        assertThat(devin.sent).hasSize(sentBefore);
        assertThat(useCase.get(started.id()).block().attachments()).isEmpty();
        // the words alone still go
        useCase.message(started.id(), "look at the login page", List.of()).block();
        assertThat(devin.sent).hasSize(sentBefore + 1);
    }

    @Test
    void aMessageWhosePictureIsRefusedForAReasonOfItsOwnSaysThatReason() {
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = waitingForThePerson(useCase);
        int sentBefore = devin.sent.size();
        devin.uploadError = new DevinApiException(415, "Unsupported Media Type");

        assertThatThrownBy(() -> useCase.message(started.id(), "look", List.of(image("After.png", "png", picture)))
                .block()).isInstanceOf(IllegalStateException.class)
                .hasMessage("The picture could not be uploaded (Devin answered 415: Unsupported Media Type). The "
                        + "message was not sent. Send it again without the picture.");
        assertThat(triesOf("screenshot-1")).hasSize(1);
        assertThat(devin.sent).hasSize(sentBefore);
    }

    @Test
    void aMessageWhosePictureCannotBeMadeSmallerIsNotSent() {
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = waitingForThePerson(useCase);
        int sentBefore = devin.sent.size();
        devin.maxUploadBytes = NOTHING_FITS;
        byte[] webp = Arrays.copyOf("RIFF\u0010\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1), 100_000);

        assertThatThrownBy(() -> useCase.message(started.id(), "look", List.of(image(" ", "webp", webp))).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("A picture is too large for this connection (413 at 97 KB) and could not be made smaller. "
                        + "The message was not sent. Send it again without the picture.");
        assertThat(devin.sent).hasSize(sentBefore);
    }

    // ── the pieces ───────────────────────────────────────────────────────────

    @Test
    void theNextPictureDoesNotRepeatTheSizesThatWereRefused() {
        devin.maxUploadBytes = LIMIT;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(List.of(image("error.png", "png", picture),
                image("after.png", "png", picture)))).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        List<FakeDevin.UploadTry> first = triesOf("screenshot-1");
        assertThat(first.size()).isGreaterThan(2);
        // the second is tried as it is, in case the limit was raised, and then goes at a size known to pass
        List<FakeDevin.UploadTry> second = triesOf("screenshot-2");
        assertThat(second).extracting(FakeDevin.UploadTry::name)
                .containsExactly("screenshot-2.png", "screenshot-2-small.jpg");
        assertThat(second.get(1).bytes()).isLessThanOrEqualTo(first.get(first.size() - 1).bytes());
        assertThat(done.attachments()).extracting(Attachment::sentAs)
                .containsExactly("screenshot-1-small.jpg", "screenshot-2-small.jpg");

        // and so does a picture sent with a message later, in the same run of the app
        DevinTriage waiting = waitingForThePerson(useCase);
        devin.uploadTries.clear();
        useCase.message(waiting.id(), "and now", List.of(image("later.png", "png", picture))).block();
        assertThat(devin.uploadTries).extracting(FakeDevin.UploadTry::contentType)
                .containsExactly("image/png", "image/jpeg");
    }

    @Test
    void theSmallerCopyIsNamedAfterThePicture() {
        assertThat(DevinTriageUseCase.smallerName("screenshot-1.png")).isEqualTo("screenshot-1-small.jpg");
        assertThat(DevinTriageUseCase.smallerName("screenshot-12.jpg")).isEqualTo("screenshot-12-small.jpg");
    }

    @Test
    void anAttachmentSavedBeforeThereWereSmallerCopiesStillReadsAndIsSavedTheSame() throws IOException {
        String before = "{\"name\":\"triage-evidence.zip\",\"url\":\"https://files.example/1\",\"bytes\":2048}";

        Attachment read = mapper.readValue(before, Attachment.class);

        assertThat(read).isEqualTo(new Attachment("triage-evidence.zip", "https://files.example/1", 2048));
        assertThat(read.sentAs()).isNull();
        assertThat(mapper.writeValueAsString(read)).isEqualTo(before);
        // a smaller copy keeps the name Devin has it under
        Attachment copy = new Attachment("screenshot-1.png", "https://files.example/2", 90_000,
                "screenshot-1-small.jpg");
        assertThat(mapper.writeValueAsString(copy)).contains("\"sentAs\":\"screenshot-1-small.jpg\"");
        assertThat(mapper.readValue(mapper.writeValueAsString(copy), Attachment.class)).isEqualTo(copy);
    }

    @Test
    void thePromptNamesEachPictureAsDevinHasItAndTheOnesItDoesNotHave() {
        DevinTriageRequest request = request(List.of());
        List<EvidenceItem> evidence = new ArrayList<>();
        for (int number = 1; number <= 4; number++) {
            evidence.add(new EvidenceItem("screenshot-" + number + ".png", EvidenceItem.Kind.IMAGE,
                    "Screenshot from the user (shot " + number + ")", null, 500_000, true));
        }
        List<Attachment> attachments = List.of(new Attachment("screenshot-1.png", "u1", 500_000),
                new Attachment("screenshot-2.png", "u2", 90_000, "screenshot-2-small.jpg"));

        String prompt = TriagePrompt.build(request, evidence, attachments, List.of(), null, 0);

        assertThat(prompt).contains("## Attachments\n"
                + "- screenshot-1.png: Screenshot from the user (shot 1)\n"
                + "- screenshot-2-small.jpg: Screenshot from the user (shot 2) (a smaller copy of the person's "
                + "screenshot; small text may be hard to read, ask if you need a detail)\n\n")
                // the two that did not get through are named in a part of their own
                .contains("## Pictures you do not have\nThe person attached 2 screenshots (screenshot-3.png, "
                        + "screenshot-4.png), but this connection could not carry them.");
        // with nothing attached and nothing missing there is no such part
        assertThat(TriagePrompt.build(request, List.of(), List.of(), List.of(), null, 0))
                .doesNotContain("## Attachments");
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private DevinTriageUseCase useCase() {
        DevinProperties properties = new DevinProperties("https://devin.example.test", "org-1", "tok", null,
                Duration.ofSeconds(5), null, new DevinProperties.Evidence(0, 0, 0, 0, 0, null, 0, 0, 0, List.of()),
                new DevinProperties.Poll(Duration.ofMillis(20), Duration.ofMillis(50), 3), List.of("triage-agent"), 25,
                null, null, null, null);
        RepoSourcePort repos = (repo, workDir) -> Mono.just(deployRepo);
        // no test here names a namespace, so the cluster is never asked
        OcCliPort oc = new OcCliPort() {
            @Override
            public Optional<String> binary() {
                return Optional.empty();
            }

            @Override
            public Mono<OcResult> run(List<String> args, Duration timeout) {
                return Mono.error(new IllegalStateException("oc is not part of these tests"));
            }
        };
        WorkspaceInboundPort workspace = new WorkspaceInboundPort() {
            @Override
            public Path directory() {
                return workspaceDir;
            }

            @Override
            public Mono<WorkspaceStatus> status() {
                throw new UnsupportedOperationException();
            }

            @Override
            public RepoPlan plan(String reference) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Mono<RepoResult> use(String reference, String branch, boolean update) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Mono<RepoBranches> branches(String name, boolean refresh) {
                throw new UnsupportedOperationException();
            }
        };
        // these triages name no cluster, so nothing is asked of the deploy repositories
        DeployScopeInboundPort deploys = new DeployScopeInboundPort() {
            @Override
            public Mono<DeployScope> scope(Query query) {
                return Mono.just(DeployScope.empty("No deploy repository in this test."));
            }

            @Override
            public List<DeployEnvironment> releases(Path checkout) {
                return List.of();
            }
        };
        DevinTriageUseCase useCase = new DevinTriageUseCase(devin, repos, store,
                new ClusterUseCase(oc, mapper, 30, 20000), workspace, deploys, properties, mapper, Clock.systemUTC());
        created.add(useCase);
        return useCase;
    }

    /** A triage about the code repository Devin has, and any others; no cluster, so only these files are sent. */
    private static DevinTriageRequest request(List<ImageInput> images, RepoTarget... more) {
        List<RepoTarget> repos = new ArrayList<>(List.of(CODE));
        repos.addAll(List.of(more));
        return DevinTriageRequest.of(null, "The checkout page shows an error after login", images, repos, null,
                PlaybookChoice.generate(), null, false);
    }

    private static ImageInput image(String name, String type, byte[] bytes) {
        return new ImageInput(name, "data:image/" + type + ";base64," + Base64.getEncoder().encodeToString(bytes));
    }

    /** Starts a triage without pictures and waits until Devin asks the person something. */
    private DevinTriage waitingForThePerson(DevinTriageUseCase useCase) {
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriage started = useCase.start(request(List.of())).block();
        return await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);
    }

    private List<FakeDevin.UploadTry> triesOf(String prefix) {
        return devin.uploadTries.stream().filter(next -> next.name().startsWith(prefix)).toList();
    }

    /** A size as the timeline writes it. */
    private static String kilobytes(long bytes) {
        return Math.max(1, bytes / 1024) + " KB";
    }

    private static DevinTriage await(DevinTriageUseCase useCase, String id, Predicate<DevinTriage> condition) {
        long deadline = System.currentTimeMillis() + 10_000;
        DevinTriage triage = useCase.get(id).block();
        while (!condition.test(triage)) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out; triage is " + triage.stage() + " " + triage.error() + "\n"
                        + triage.timeline());
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            triage = useCase.get(id).block();
        }
        return triage;
    }
}
