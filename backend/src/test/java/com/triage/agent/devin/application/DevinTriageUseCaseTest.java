package com.triage.agent.devin.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.triage.agent.cluster.application.ClusterUseCase;
import com.triage.agent.cluster.domain.OcResult;
import com.triage.agent.cluster.ports.outbound.OcCliPort;
import com.triage.agent.devin.adapters.outbound.FileTriageStoreAdapter;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.Attachment;
import com.triage.agent.devin.domain.ClusterTarget;
import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinCheck;
import com.triage.agent.devin.domain.DevinMessage;
import com.triage.agent.devin.domain.DevinProgress;
import com.triage.agent.devin.domain.SessionStage;
import com.triage.agent.devin.domain.EvidenceRequest;
import com.triage.agent.deploy.application.ReleaseScanner;
import com.triage.agent.deploy.domain.DeployEnvironment;
import com.triage.agent.deploy.domain.DeployScope;
import com.triage.agent.deploy.ports.inbound.DeployScopeInboundPort;
import com.triage.agent.devin.domain.TriagePrompt;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.EvidenceBundle;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.ImageInput;
import com.triage.agent.devin.domain.NewSession;
import com.triage.agent.devin.domain.PlaybookChoice;
import com.triage.agent.devin.domain.PlaybookInfo;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.devin.domain.TimelineEntry;
import com.triage.agent.devin.domain.TriageStage;
import com.triage.agent.devin.ports.outbound.RepoSourcePort;

import reactor.core.publisher.Mono;

class DevinTriageUseCaseTest {

    private static final String DEPLOYMENT = """
            {"kind":"Deployment","metadata":{"name":"checkout"},
             "spec":{"selector":{"matchLabels":{"app":"checkout","tier":"web"}},
              "template":{"spec":{"volumes":[{"name":"cfg","configMap":{"name":"checkout-config"}}],
               "containers":[{"name":"app","envFrom":[{"configMapRef":{"name":"checkout-env"}}],
                 "env":[{"name":"DB_PASSWORD","value":"hunter2hunter2"}]}]}}}}""";
    private static final String STATEFULSET = """
            {"kind":"StatefulSet","metadata":{"name":"db"},"spec":{"selector":{"matchLabels":{"app":"db"}}}}""";
    /** name, phase, containers, ready, restarts, waiting, last exit, init containers, init restarts */
    private static final List<String> POD_ROWS = List.of(
            "checkout-7d9f8-abcde   Running     app,istio-proxy   false,true   4,0   CrashLoopBackOff   Error       init-db   0",
            "checkout-7d9f8-fghij   Running     app,istio-proxy   true,true    0,0   <none>             <none>      init-db   0",
            "redis-0                Running     redis             false        7     CrashLoopBackOff   OOMKilled   <none>    <none>",
            "db-0                   Running     db                true         0     <none>             <none>      <none>    <none>",
            "report-job-x7k2p       Succeeded   report            false        0     <none>             Completed   <none>    <none>");

    @TempDir
    Path home;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private FakeOc oc;
    private FakeDevin devin;
    private FileTriageStoreAdapter store;
    private Path cdRepo;
    private Path workspaceDir;
    private final List<RepoTarget> checkedOut = new CopyOnWriteArrayList<>();
    private final List<DevinTriageUseCase> created = new CopyOnWriteArrayList<>();
    private List<String> redactPatterns = List.of();
    private String attachments;
    private int inlineChunkChars;
    /** triage.devin.commands: null leaves shell commands on and the time one may take as it is */
    private String shell;
    private Duration commandTimeout;
    /** what the deploy repositories say belongs to a triage, and what each scope was asked */
    private DeployScope scope = DeployScope.empty("No release in checkout-cd deploys to namespace checkout.");
    private final List<DeployScopeInboundPort.Query> scopeQueries = new CopyOnWriteArrayList<>();
    private final DeployScopeInboundPort deploys = new DeployScopeInboundPort() {
        @Override
        public Mono<DeployScope> scope(Query query) {
            scopeQueries.add(query);
            return Mono.just(scope);
        }

        @Override
        public List<DeployEnvironment> releases(Path checkout) {
            return ReleaseScanner.scan(checkout);
        }
    };

    @BeforeEach
    void setUp() throws IOException {
        oc = new FakeOc();
        devin = new FakeDevin();
        store = new FileTriageStoreAdapter(home.toString(), mapper);
        workspaceDir = Files.createDirectories(home.resolve("workspace"));
        cdRepo = Files.createDirectories(workspaceDir.resolve("checkout-cd"));
        Files.createDirectories(cdRepo.resolve("k8s-cd/releases/test/uat/east"));
        Files.writeString(cdRepo.resolve("k8s-cd/releases/test/uat/east/values.yaml"),
                "namespace: checkout\nclusterURL: east.example.test\nenv:\n  PRICING_URL: http://pricing:8081\n"
                        + "  DB_PASSWORD: hunter2hunter2\n  ACCOUNT: ACC-12345678\n");
        Files.createDirectories(cdRepo.resolve("k8s-cd/releases/prod/Prod/west"));
        Files.writeString(cdRepo.resolve("k8s-cd/releases/prod/Prod/west/values.yaml"),
                "# production\nnamespace: \"checkout-prod\"\nclusterURL: west.example.test # main\n");
        Files.writeString(cdRepo.resolve("tls.key"), "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----\n");
        Files.createDirectories(cdRepo.resolve(".git"));
        Files.writeString(cdRepo.resolve(".git/config"), "[core]\n");
        Files.createDirectories(cdRepo.resolve("node_modules/x"));
        Files.writeString(cdRepo.resolve("node_modules/x/index.js"), "x");
    }

    /** Stops watching sessions that a test left running, so nothing writes while the folder is removed. */
    @AfterEach
    void stopBackgroundWork() throws InterruptedException {
        created.forEach(DevinTriageUseCase::cancelAllForTest);
        Thread.sleep(60);
    }

    private DevinTriageUseCase useCase() {
        DevinProperties properties = new DevinProperties("https://devin.example", "org-1", "tok", null,
                Duration.ofSeconds(5), null,
                new DevinProperties.Evidence(0, 0, 0, 0, 0, null, 0, 0, inlineChunkChars, redactPatterns),
                new DevinProperties.Poll(Duration.ofMillis(20), Duration.ofMillis(50), 3), List.of("triage-agent"), 25,
                null, attachments, null, null, new DevinProperties.Commands(shell, commandTimeout));
        RepoSourcePort repos = (repo, workDir) -> {
            checkedOut.add(repo);
            return Mono.just(cdRepo);
        };
        WorkspaceInboundPort workspace = new WorkspaceInboundPort() {
            @Override
            public Path directory() {
                return workspaceDir;
            }

            @Override
            public Mono<WorkspaceStatus> status() {
                return Mono.just(new WorkspaceStatus(workspaceDir.toString(), true, "/usr/bin/git", "git version 2.44.0",
                        "https://github.example", List.of("github.example"), List.of(), null));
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
        DevinTriageUseCase useCase = new DevinTriageUseCase(devin, repos, store,
                new ClusterUseCase(oc, mapper, 30, 20000), workspace, deploys, properties, mapper, Clock.systemUTC());
        created.add(useCase);
        return useCase;
    }

    private static DevinTriageRequest request(boolean review, PlaybookChoice playbook) {
        return request(review, playbook, "checkout", "checkout", false);
    }

    private static DevinTriageRequest request(boolean review, PlaybookChoice playbook, String namespace,
            String workload, boolean autoCollect) {
        return new DevinTriageRequest(null, "Checkout pods crash on start in UAT since this morning",
                List.of(new ImageInput("error.png", "data:image/png;base64,"
                        + Base64.getEncoder().encodeToString(new byte[] {(byte) 0x89, 'P', 'N', 'G'}))),
                List.of(new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null),
                        new RepoTarget("acme/checkout-cd", "release", RepoTarget.Role.DEPLOY, false, null)),
                new ClusterTarget("uat-east", namespace, workload, "2h", "test / uat / east",
                        "k8s-cd/releases/test/uat/east/values.yaml"), playbook, null, review, autoCollect, null,
                List.of());
    }

    private static DevinTriage await(DevinTriageUseCase useCase, String id, Predicate<DevinTriage> condition) {
        long deadline = System.currentTimeMillis() + 10_000;
        DevinTriage triage = useCase.get(id).block();
        while (!condition.test(triage)) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("timed out; triage is " + triage.stage() + " " + triage.error() + "\n"
                        + triage.requests() + "\n" + triage.timeline());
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

    /** The oc commands run for evidence, without the ones that only describe this Mac's logins. */
    private List<List<String>> evidenceCalls() {
        return oc.calls.stream().filter(args -> !List.of("config", "version", "whoami").contains(args.get(0))).toList();
    }

    @Test
    void gathersEvidenceUploadsItAndFollowsTheSessionToTheEnd() throws IOException {
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE
                && t.session().structuredOutput() != null);

        // cluster evidence: through the read-only policy, scoped to the namespace and context
        assertThat(oc.calls).allSatisfy(args -> assertThat(args).contains("-n", "checkout", "--context", "uat-east"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("get", "pods", "-l", "app=checkout,tier=web"));
        // each container has its own log, so a chatty sidecar cannot push the application's lines out
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("logs", "checkout-7d9f8-abcde", "-c", "app",
                "--since", "2h"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("logs", "checkout-7d9f8-abcde", "-c",
                "istio-proxy"));
        // the previous run only of the container that restarted
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("logs", "checkout-7d9f8-abcde", "-c", "app",
                "--previous"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("-c", "istio-proxy", "--previous"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("logs", "checkout-7d9f8-fghij", "--previous"));
        // the init container of the pod that is not ready, not of the healthy one
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("logs", "checkout-7d9f8-abcde", "-c", "init-db"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("logs", "checkout-7d9f8-fghij", "-c", "init-db"));
        // a crashing pod of another workload in the namespace is named, but its logs are not taken
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("logs", "redis-0"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("describe", "pod", "redis-0"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("report-job-x7k2p"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("logs", "db-0"));
        // the config maps the deployment reads, warning events, what else runs there
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("get", "configmap", "checkout-config", "yaml"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("get", "configmap", "checkout-env"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("get", "events", "--field-selector",
                "type!=Normal"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("rollout", "history", "deployment/checkout"));
        assertThat(done.observations()).anySatisfy(line -> assertThat(line).contains("5 pods", "2 unhealthy"));
        assertThat(done.observations()).anySatisfy(line -> assertThat(line).contains("checkout-7d9f8-abcde", "not ready",
                "4 restarts", "CrashLoopBackOff"));
        assertThat(done.observations()).anySatisfy(line -> assertThat(line).contains("not part of this triage",
                "redis-0", "OOMKilled", "not collected"));
        // the person named the workload, so the deploy repositories were not asked
        assertThat(scopeQueries).isEmpty();

        // the CD repo Devin cannot see was fetched and uploaded; the synced code repo was not
        assertThat(checkedOut).extracting(RepoTarget::repo).containsExactly("acme/checkout-cd");
        assertThat(devin.uploads).containsExactlyInAnyOrder(EvidenceBundle.NAME, "repo-acme__checkout-cd@release.zip",
                "screenshot-1.png");

        var session = devin.sessions.get(0);
        assertThat(session.repos()).containsExactly("acme/checkout");
        assertThat(session.attachmentUrls()).hasSize(3);
        assertThat(session.maxAcuLimit()).isEqualTo(25);
        assertThat(session.tags()).contains("triage-agent", started.id());
        assertThat(session.prompt()).contains("Checkout pods crash", "namespace: checkout",
                "repo-acme__checkout-cd@release.zip", "acme/checkout-cd (deploy repository, branch release)",
                "environment: test / uat / east", "k8s-cd/releases/test/uat/east/values.yaml",
                "What the collecting app noticed", "OOMKilled", "```" + TriagePrompt.REQUEST_BLOCK);
        assertThat(done.delivery()).isEqualTo(DevinTriage.ATTACHED);
        assertThat(session.structuredOutputSchema()).containsKey("properties");

        // a playbook was generated and stored in Devin
        assertThat(devin.createdPlaybooks).hasSize(1);
        assertThat(session.playbookId()).isEqualTo(devin.createdPlaybooks.get(0).playbookId());
        assertThat(done.playbook().source()).isEqualTo(PlaybookInfo.Source.GENERATED);

        // Devin's messages are in the timeline, user echoes are not; the PR is noted
        assertThat(done.timeline()).anySatisfy(entry -> {
            assertThat(entry.kind()).isEqualTo(TimelineEntry.DEVIN);
            assertThat(entry.text()).startsWith("Found it");
        });
        assertThat(done.timeline()).noneSatisfy(entry -> assertThat(entry.text()).contains("echo of the prompt"));
        assertThat(done.timeline()).anySatisfy(entry -> assertThat(entry.text()).contains("pull/3"));
        assertThat(done.liveStatus()).isEqualTo("Found it: PRICING_URL points at the wrong port");

        // the evidence on disk is what was sent: secrets masked, keys and .git left out
        Path folder = store.folder(started.id());
        try (ZipFile zip = new ZipFile(folder.resolve("repo-acme__checkout-cd@release.zip").toFile())) {
            assertThat(zip.getEntry("checkout-cd/.git/config")).isNull();
            assertThat(zip.getEntry("checkout-cd/tls.key")).isNull();
            assertThat(zip.getEntry("checkout-cd/node_modules/x/index.js")).isNull();
            String values = new String(zip.getInputStream(zip.getEntry(
                    "checkout-cd/k8s-cd/releases/test/uat/east/values.yaml")).readAllBytes(), StandardCharsets.UTF_8);
            assertThat(values).contains("PRICING_URL: http://pricing:8081").doesNotContain("hunter2");
            assertThat(zip.getEntry("checkout-cd/PACKAGING.md")).isNotNull();
        }
        try (ZipFile zip = new ZipFile(folder.resolve(EvidenceBundle.NAME).toFile())) {
            assertThat(zip.getEntry(EvidenceBundle.MANIFEST)).isNotNull();
            String logs = zip.stream().filter(e -> e.getName().contains("logs-previous-checkout-7d9f8-abcde-app"))
                    .findFirst().map(e -> read(zip, e)).orElseThrow();
            assertThat(logs).startsWith("$ oc logs checkout-7d9f8-abcde -c app --previous")
                    .doesNotContain("sk_live_secret");
            String manifest = read(zip, zip.getEntry(EvidenceBundle.MANIFEST));
            assertThat(manifest).contains("What the collecting app noticed", "reads config maps checkout-config, "
                    + "checkout-env");
            String deployment = zip.stream().filter(e -> e.getName().contains("deployment-checkout")).findFirst()
                    .map(e -> read(zip, e)).orElseThrow();
            assertThat(deployment).doesNotContain("hunter2");
        }
        // the zip itself can be opened from the page, exactly as it was sent
        assertThat(useCase.evidenceFile(started.id(), EvidenceBundle.NAME).block()).exists();
        assertThat(useCase.evidenceFile(started.id(), EvidenceBundle.MANIFEST).block()).exists();
        assertThat(useCase.evidenceFile(started.id(), "../triage.json").block()).isNull();
    }

    private static String read(ZipFile zip, java.util.zip.ZipEntry entry) {
        try {
            return new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void stopsForReviewAndSendsNothingUntilApproved() {
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(true, PlaybookChoice.generate())).block();
        DevinTriage review = await(useCase, started.id(), t -> t.stage() == TriageStage.REVIEW);

        assertThat(devin.uploads).isEmpty();
        assertThat(devin.sessions).isEmpty();
        assertThat(review.evidence()).extracting(EvidenceItem::kind).contains(EvidenceItem.Kind.LOGS,
                EvidenceItem.Kind.REPOSITORY, EvidenceItem.Kind.IMAGE, EvidenceItem.Kind.MANIFEST,
                EvidenceItem.Kind.BUNDLE);
        assertThat(review.observations()).isNotEmpty();

        useCase.launch(started.id()).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);
        assertThat(devin.sessions).hasSize(1);
    }

    @Test
    void reusesAGeneratedPlaybookForTheSameRepositories() {
        DevinTriageUseCase useCase = useCase();
        DevinTriage first = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, first.id(), t -> t.stage() == TriageStage.DONE);

        DevinTriage second = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, second.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.createdPlaybooks).hasSize(1);
        assertThat(done.playbook().source()).isEqualTo(PlaybookInfo.Source.REUSED);
        assertThat(devin.sessions.get(1).playbookId()).isEqualTo(devin.sessions.get(0).playbookId());
    }

    @Test
    void putsThePlaybookInThePromptWhenDevinWillNotStoreIt() {
        devin.createPlaybookError = new DevinApiException(410, "Playbooks are moving to Skills");
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(done.playbook().source()).isEqualTo(PlaybookInfo.Source.INLINE);
        assertThat(devin.sessions.get(0).playbookId()).isNull();
        assertThat(devin.sessions.get(0).prompt()).contains("## How to work (playbook)", "## Forbidden Actions");
    }

    @Test
    void usesTheUsersOwnPlaybook() {
        devin.playbooks.put("playbook-team", new com.triage.agent.devin.domain.Playbook("playbook-team",
                "Team triage", "...", null));
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, new PlaybookChoice(PlaybookChoice.Mode.EXISTING,
                "playbook-team", null))).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.createdPlaybooks).isEmpty();
        assertThat(devin.sessions.get(0).playbookId()).isEqualTo("playbook-team");
        assertThat(done.playbook().source()).isEqualTo(PlaybookInfo.Source.PROVIDED);
    }

    @Test
    void anExpiredOcLoginStopsTheTriageWithWhatToDo() {
        oc.expired = true;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage failed = await(useCase, started.id(), t -> t.stage() == TriageStage.FAILED);

        assertThat(failed.error()).contains("oc login").contains("uat-east");
        assertThat(devin.uploads).isEmpty();
    }

    @Test
    void asksForTheUsersReplyAndRelaysIt() {
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);

        devin.script = one("running", "finished");
        useCase.message(started.id(), "The pricing service moved to port 8081 last week").block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.sent).containsExactly("The pricing service moved to port 8081 last week");
        assertThat(done.timeline()).anySatisfy(entry -> assertThat(entry.kind()).isEqualTo(TimelineEntry.USER));
    }

    @Test
    void picturesSentWithAMessageAreUploadedAndGoWithIt() {
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);
        int uploadedBefore = devin.uploads.size();

        devin.script = one("running", "finished");
        DevinTriage sent = useCase.message(started.id(), "This is what the page shows now",
                List.of(picture("After the fix.png", "png"), picture("console.jpeg", "jpeg"))).block();

        // the session began with one screenshot, so these are the second and the third
        assertThat(devin.uploads.subList(uploadedBefore, devin.uploads.size()))
                .containsExactly("screenshot-2.png", "screenshot-3.jpg");
        assertThat(devin.sentWithFiles.get(devin.sentWithFiles.size() - 1)).isEqualTo(new FakeDevin.Sent(
                "This is what the page shows now",
                List.of("https://files.example/screenshot-2.png", "https://files.example/screenshot-3.jpg")));
        assertThat(sent.evidence()).filteredOn(item -> item.kind() == EvidenceItem.Kind.IMAGE)
                .extracting(EvidenceItem::name).containsExactly("screenshot-1.png", "screenshot-2.png", "screenshot-3.jpg");
        assertThat(sent.evidence()).anySatisfy(item -> assertThat(item.description())
                .isEqualTo("Screenshot sent with a message (After the fix.png)"));
        // the message keeps its pictures, so the chat shows them with it
        assertThat(sent.timeline()).anySatisfy(entry -> {
            assertThat(entry.kind()).isEqualTo(TimelineEntry.USER);
            assertThat(entry.text()).isEqualTo("This is what the page shows now");
            assertThat(entry.files()).containsExactly("screenshot-2.png", "screenshot-3.jpg");
        });
    }

    @Test
    void aPictureCanBeSentWithNothingTyped() {
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);

        useCase.message(started.id(), " ", List.of(picture("dialog.png", "png"))).block();

        assertThat(devin.sentWithFiles.get(devin.sentWithFiles.size() - 1).message()).isEqualTo("See the attached picture.");
        assertThat(devin.sentWithFiles.get(devin.sentWithFiles.size() - 1).attachmentUrls()).hasSize(1);
        // with neither words nor a picture there is nothing to send
        assertThatThrownBy(() -> useCase.message(started.id(), " ", List.of()).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Write a message first.");
    }

    @Test
    void aMessageWithSomethingThatIsNotAPictureIsNotSent() {
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);
        int sentBefore = devin.sent.size();
        int uploadedBefore = devin.uploads.size();

        assertThatThrownBy(() -> useCase.message(started.id(), "look", List.of(picture("fine.png", "png"),
                new ImageInput("notes.pdf", "data:application/pdf;base64,JVBERg=="))).block())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("notes.pdf is not a PNG, JPEG, GIF or WebP image under 10 MB.");
        assertThat(devin.sent).hasSize(sentBefore);
        assertThat(devin.uploads).hasSize(uploadedBefore);
    }

    @Test
    void picturesCannotGoWithAMessageWhenThisDevinTakesNoUploads() {
        attachments = "off";
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);
        int sentBefore = devin.sent.size();

        assertThatThrownBy(() -> useCase.message(started.id(), "look", List.of(picture("dialog.png", "png"))).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("This Devin does not take uploaded files, so pictures cannot go with a message. Send the "
                        + "message without them.");
        assertThat(devin.sent).hasSize(sentBefore);
        assertThat(devin.uploads).isEmpty();
        // the words alone still go
        useCase.message(started.id(), "look at the login page", List.of()).block();
        assertThat(devin.sent).hasSize(sentBefore + 1);
    }

    @Test
    void aPictureStillGoesWithAMessageWhenOnlyLargeFilesWentAsText() {
        // this connection takes small uploads only: the zips are refused for their size and go as text
        devin.maxUploadBytes = 200;
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage waiting = await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);
        assertThat(waiting.delivery()).isEqualTo(DevinTriage.INLINE);
        assertThat(waiting.attachments()).extracting(Attachment::name).containsExactly("screenshot-1.png");

        DevinTriage sent = useCase.message(started.id(), "look", List.of(picture("dialog.png", "png"))).block();

        assertThat(devin.sentWithFiles.get(devin.sentWithFiles.size() - 1).attachmentUrls())
                .containsExactly("https://files.example/screenshot-2.png");
        assertThat(sent.attachments()).extracting(Attachment::name).contains("screenshot-2.png");
    }

    @Test
    void aConnectionThatRoutesNoUploadsSaysSoWhenAPictureIsSentWithAMessage() {
        devin.uploadError = new DevinApiException(404, "no Route matched with those values");
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);
        int sentBefore = devin.sent.size();

        assertThatThrownBy(() -> useCase.message(started.id(), "look", List.of(picture("dialog.png", "png"))).block())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("This Devin does not take uploaded files");
        assertThat(devin.sent).hasSize(sentBefore);
    }

    private static ImageInput picture(String name, String type) {
        return new ImageInput(name, "data:image/" + type + ";base64,"
                + Base64.getEncoder().encodeToString(new byte[] {(byte) 0x89, 'P', 'N', 'G'}));
    }

    @Test
    void cancellingEndsTheDevinSession() {
        devin.script = one("running", "working");
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.RUNNING);

        DevinTriage cancelled = useCase.cancel(started.id()).block();

        assertThat(cancelled.stage()).isEqualTo(TriageStage.CANCELLED);
        assertThat(devin.terminated).containsExactly("devin-abc");
    }

    @Test
    void lostAccessStopsWatchingAndCheckAgainResumes() {
        devin.script = one("running", "working");
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.RUNNING);

        devin.getSessionError = new DevinApiException(401, "token expired");
        DevinTriage stopped = await(useCase, started.id(), t -> t.error() != null);
        assertThat(stopped.error()).contains("401");

        devin.getSessionError = null;
        devin.script = one("exit", null);
        useCase.refresh(started.id()).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);
    }

    @Test
    void aTriageSurvivesARestartAndWatchingResumes() {
        devin.script = one("running", "working");
        DevinTriageUseCase first = useCase();
        DevinTriage started = first.start(request(false, PlaybookChoice.generate())).block();
        await(first, started.id(), t -> t.stage() == TriageStage.RUNNING);
        first.cancelAllForTest();

        devin.script = one("exit", null);
        DevinTriageUseCase second = useCase();
        second.resume();

        DevinTriage done = await(second, started.id(), t -> t.stage() == TriageStage.DONE);
        assertThat(done.evidence()).isNotEmpty();
        assertThat(done.timeline().get(0).text()).startsWith("Started");
    }

    @Test
    void refusesARequestWithNothingToWorkFrom() {
        DevinTriageUseCase useCase = useCase();

        assertThatThrownBy(() -> useCase.start(DevinTriageRequest.of(null, "", List.of(), List.of(), null, null,
                null, false)).block()).hasMessageContaining("Describe the problem");
        assertThatThrownBy(() -> useCase.start(DevinTriageRequest.of(null, "broken", List.of(),
                List.of(new RepoTarget("not a repo", null, null, true, null)), null, null, null, false)).block())
                .hasMessageContaining("owner/name");
        assertThatThrownBy(() -> useCase.start(DevinTriageRequest.of(null, "broken", List.of(), List.of(),
                ClusterTarget.of(null, "Not A Namespace", null, null), null, null, false)).block())
                .hasMessageContaining("namespace");
        assertThatThrownBy(() -> useCase.start(DevinTriageRequest.of(null, "broken", List.of(), List.of(),
                ClusterTarget.of(null, "checkout", "checkout;rm", null), null, null, false)).block())
                .hasMessageContaining("checkout;rm");
        assertThatThrownBy(() -> useCase.start(DevinTriageRequest.of(null, "broken", List.of(), List.of(),
                ClusterTarget.of(null, "checkout", null, "yesterday"), null, null, false)).block())
                .hasMessageContaining("30m");
    }

    // ── what is gathered ─────────────────────────────────────────────────────

    @Test
    void looksAtEveryKindOfWorkloadTheUserNames() {
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(true, PlaybookChoice.generate(), "checkout",
                "checkout, statefulset/db ghost checkout-7d9f8-fghij app=worker", false)).block();
        DevinTriage review = await(useCase, started.id(), t -> t.stage() == TriageStage.REVIEW);

        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("describe", "statefulset", "db"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("rollout", "history", "statefulset/db"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("logs", "db-0", "-c", "db"));
        // a pod named directly
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("describe", "pod", "checkout-7d9f8-fghij"));
        // a name that is nothing: tried as each kind, then said plainly
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("get", "daemonset", "ghost"));
        assertThat(review.observations()).anySatisfy(line -> assertThat(line).contains("named ghost was found")
                .startsWith("No deployment"));
        assertThat(review.observations()).contains("No pods match app=worker.");
        // a failed guess is not kept as evidence
        assertThat(review.evidence()).noneSatisfy(item -> assertThat(item.name()).contains("ghost"));
    }

    @Test
    void takesLogsOnlyFromTheDeploymentsTheDeployRepositoryNames() {
        scope = new DeployScope(List.of(new DeployScope.Release("checkout-cd",
                "k8s-cd/releases/test/uat/east/values.yaml", "checkout", "east.example.test",
                List.of("deployment/checkout"), "rendered with helm template")),
                List.of(new DeployScope.DeployRepo("checkout-cd", cdRepo.toString(),
                        "https://github.example/acme/checkout-cd.git", "acme/checkout")), List.of());
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(true, PlaybookChoice.generate(), "checkout", null, false)).block();
        DevinTriage review = await(useCase, started.id(), t -> t.stage() == TriageStage.REVIEW);

        // asked with the picked repositories, the namespace, the login and the release picked
        assertThat(scopeQueries).singleElement().satisfies(query -> {
            assertThat(query.repos()).containsExactly("acme/checkout", "acme/checkout-cd");
            assertThat(query.namespace()).isEqualTo("checkout");
            assertThat(query.context()).isEqualTo("uat-east");
            assertThat(query.valuesFile()).isEqualTo("k8s-cd/releases/test/uat/east/values.yaml");
        });
        assertThat(review.request().cluster().workloads()).containsExactly("deployment/checkout");
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("get", "deployment", "checkout"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("logs", "checkout-7d9f8-abcde"));
        // nothing from the other pods of the namespace
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("logs", "redis-0"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("logs", "db-0"));
        assertThat(review.timeline()).anySatisfy(entry -> assertThat(entry.text()).contains("Logs only from "
                + "deployment/checkout", "checkout-cd", "rendered with helm template"));
    }

    @Test
    void addsTheDeployRepositoryOfACodeRepositoryForDevin() {
        scope = new DeployScope(List.of(), List.of(new DeployScope.DeployRepo("payments-cd", cdRepo.toString(),
                "https://github.example/acme/payments-cd.git", "acme/payments")), List.of());
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(true, PlaybookChoice.generate(), "checkout", null, false)).block();
        DevinTriage review = await(useCase, started.id(), t -> t.stage() == TriageStage.REVIEW);

        assertThat(review.request().repos()).anySatisfy(repo -> {
            assertThat(repo.repo()).isEqualTo("acme/payments-cd");
            assertThat(repo.role()).isEqualTo(RepoTarget.Role.DEPLOY);
            assertThat(repo.devinHasAccess()).isFalse();
            assertThat(repo.localPath()).isEqualTo(cdRepo.toString());
        });
        assertThat(checkedOut).extracting(RepoTarget::repo).contains("acme/payments-cd");
        assertThat(review.timeline()).anySatisfy(entry -> assertThat(entry.text()).contains(
                "Added the deploy repository payments-cd of payments"));
    }

    @Test
    void asksBeforeTakingLogsOfAPodOutsideTheTriage() {
        ClusterTarget target = ClusterTarget.of("uat-east", "checkout", "deployment/checkout", null);

        assertThat(OcKind.ofTriageWorkloads(target, List.of("logs", "checkout-7d9f8-abcde", "-c", "app")))
                .isTrue();
        assertThat(OcKind.ofTriageWorkloads(target, List.of("logs", "deployment/checkout"))).isTrue();
        assertThat(OcKind.ofTriageWorkloads(target, List.of("logs", "redis-0", "--previous"))).isFalse();
        assertThat(OcKind.ofTriageWorkloads(target, List.of("logs", "-l", "app=redis"))).isFalse();
        // other commands are not limited here
        assertThat(OcKind.ofTriageWorkloads(target, List.of("describe", "pod", "redis-0"))).isTrue();
        // with no workload known, every pod's logs wait for the person
        assertThat(OcKind.ofTriageWorkloads(ClusterTarget.of(null, "checkout", null, null),
                List.of("logs", "checkout-7d9f8-abcde"))).isFalse();
    }

    @Test
    void collectsNoPodLogsWhenNoDeploymentCanBeFound() {
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(true, PlaybookChoice.generate(), "checkout", null, false)).block();
        DevinTriage review = await(useCase, started.id(), t -> t.stage() == TriageStage.REVIEW);

        // not even the crashing pods: they may be another team's
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("logs"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("describe", "pod"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("get", "events"));
        assertThat(review.observations()).anySatisfy(line -> assertThat(line).contains("no pod logs were collected"));
        assertThat(review.timeline()).anySatisfy(entry -> assertThat(entry.text()).contains(
                "No release in checkout-cd deploys to namespace checkout"));
        assertThat(review.timeline()).anySatisfy(entry -> assertThat(entry.text()).contains(
                "no pod logs will be collected", "name the deployment under Options"));
    }

    @Test
    void hidesWhatTheUserAskedToHide() throws IOException {
        redactPatterns = List.of("ACC-[0-9]{8}", "pricing:[0-9]+");
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(true, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.REVIEW);

        Path folder = store.folder(started.id());
        try (ZipFile zip = new ZipFile(folder.resolve(EvidenceBundle.NAME).toFile())) {
            assertThat(zip.stream().map(entry -> read(zip, entry))).allSatisfy(text -> assertThat(text)
                    .doesNotContain("pricing:8080"));
        }
        try (ZipFile zip = new ZipFile(folder.resolve("repo-acme__checkout-cd@release.zip").toFile())) {
            assertThat(read(zip, zip.getEntry("checkout-cd/k8s-cd/releases/test/uat/east/values.yaml")))
                    .contains("ACCOUNT: [redacted]").doesNotContain("ACC-12345678");
        }
    }

    // ── sending ──────────────────────────────────────────────────────────────

    @Test
    void sendsTheEvidenceAsMessagesWhenUploadsAreNotAllowed() {
        devin.uploadError = new DevinApiException(404, "no Route matched with those values");
        inlineChunkChars = 4_000;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(done.delivery()).isEqualTo(DevinTriage.INLINE);
        assertThat(devin.uploads).isEmpty();
        var session = devin.sessions.get(0);
        assertThat(session.attachmentUrls()).isEmpty();
        assertThat(devin.sent.size()).isGreaterThan(1);
        assertThat(session.prompt()).contains("the evidence follows as " + devin.sent.size() + " messages",
                TriagePrompt.END_OF_EVIDENCE, "its files follow as text");
        assertThat(devin.sent.get(0)).startsWith("Evidence part 1 of " + devin.sent.size()).contains("MANIFEST.md");
        assertThat(devin.sent).allSatisfy(part -> assertThat(part.length()).isLessThanOrEqualTo(4_000));
        assertThat(devin.sent.get(devin.sent.size() - 1)).endsWith(TriagePrompt.END_OF_EVIDENCE)
                .contains("screenshot-1.png (an image cannot be sent as text)");
        String everything = String.join("\n", devin.sent);
        assertThat(everything).contains("logs-previous-checkout-7d9f8-abcde-app", "Connection refused: pricing:8080",
                "repository file checkout-cd/k8s-cd/releases/test/uat/east/values.yaml", "PRICING_URL")
                .doesNotContain("sk_live_secret", "hunter2");
        assertThat(done.timeline()).anySatisfy(entry -> assertThat(entry.text())
                .contains("does not allow file uploads"));
    }

    @Test
    void evidenceAsMessagesFitsWhatDevinTakesInOneMessage() {
        // a gateway that routes no uploads, long logs, and Devin's own limit of 30,000 characters a message
        devin.uploadError = new DevinApiException(404, "no Route matched with those values");
        devin.maxMessageChars = 30_000;
        oc.longLogs = true;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        // more than one message could hold, and not one of them was refused
        assertThat(String.join("", devin.sent).length()).isGreaterThan(30_000);
        assertThat(devin.refusedForLength).isEmpty();
        assertThat(devin.sent).allSatisfy(part -> assertThat(part.length()).isLessThanOrEqualTo(25_000));
        assertThat(devin.sent.get(0)).startsWith("Evidence part 1 of " + devin.sent.size());
        assertThat(devin.sent.get(devin.sent.size() - 1)).endsWith(TriagePrompt.END_OF_EVIDENCE);
        assertThat(devin.sessions.get(0).prompt()).contains("the evidence follows as " + devin.sent.size() + " messages");
        assertThat(done.timeline()).extracting(TimelineEntry::text)
                .contains("Sent the evidence to Devin as " + devin.sent.size() + " of " + devin.sent.size() + " messages.")
                .noneMatch(text -> text.contains("could not be sent"));
    }

    @Test
    void aMessageDevinCallsTooLongIsCutToItsLimitAndSentAgain() {
        // the app is set to longer messages than this Devin takes: its first refusal says where the limit is
        devin.uploadError = new DevinApiException(404, "no Route matched with those values");
        devin.maxMessageChars = 2_500;
        inlineChunkChars = 4_000;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        // refused once, and never sent again as it was: every message after that fits
        assertThat(devin.refusedForLength).hasSize(1);
        assertThat(devin.sendTries.stream().filter(length -> length >= 2_500)).hasSize(1);
        assertThat(devin.sent).isNotEmpty().allSatisfy(part -> assertThat(part.length()).isLessThan(2_500));
        // and all of the evidence arrived, in order, down to the line Devin waits for
        String everything = String.join("\n", devin.sent);
        assertThat(everything).contains("MANIFEST.md", "logs-previous-checkout-7d9f8-abcde-app",
                "Connection refused: pricing:8080",
                "repository file checkout-cd/k8s-cd/releases/test/uat/east/values.yaml", "PRICING_URL")
                .doesNotContain("sk_live_secret", "hunter2");
        assertThat(devin.sent.get(0)).startsWith("Evidence part 1 of ");
        assertThat(devin.sent.get(devin.sent.size() - 1)).endsWith(TriagePrompt.END_OF_EVIDENCE);
        assertThat(done.timeline()).extracting(TimelineEntry::text)
                .contains("Devin takes shorter messages than the app sent (Message is too long. Must be less than "
                        + "2500 characters.). Messages now go in parts of at most 2250 characters.")
                .noneMatch(text -> text.contains("could not be sent"))
                .anyMatch(text -> text.matches("Sent the evidence to Devin as (\\d+) of \\1 messages\\."));
    }

    @Test
    void aRefusalThatIsNotAboutLengthIsStillTriedAgain() {
        // a new session may not take messages for its first seconds
        devin.uploadError = new DevinApiException(404, "no Route matched with those values");
        devin.sendErrorOnce = new DevinApiException(409, "Session is not ready for messages");
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.sent.get(0)).startsWith("Evidence part 1 of ");
        assertThat(done.timeline()).extracting(TimelineEntry::text)
                .noneMatch(text -> text.contains("could not be sent"));
    }

    @Test
    void aLongMessageFromThePersonGoesInPartsAndThePictureWithTheLast() {
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        devin.maxMessageChars = 30_000;
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.NEEDS_YOU);
        int before = devin.sentWithFiles.size();

        String pasted = "This is the whole log:\n"
                + "2026-01-01T10:00:00Z ERROR something failed in the payment step\n".repeat(1_000).strip();
        devin.script = one("running", "finished");
        DevinTriage sent = useCase.message(started.id(), pasted, List.of(picture("after.png", "png"))).block();

        List<FakeDevin.Sent> parts = devin.sentWithFiles.subList(before, devin.sentWithFiles.size());
        assertThat(pasted.length()).isGreaterThan(60_000);
        assertThat(devin.refusedForLength).isEmpty();
        assertThat(parts).hasSize(3).allSatisfy(part -> assertThat(part.message().length()).isLessThan(30_000));
        assertThat(parts.get(0).message()).startsWith("This is the whole log:")
                .endsWith("wait for part 3 before you act on it.]");
        assertThat(parts.get(2).message()).startsWith("[Part 3 of 3, continuing the message before this one.]")
                .endsWith("something failed in the payment step");
        // the picture goes with the last part, when Devin has all of the text
        assertThat(parts.get(0).attachmentUrls()).isEmpty();
        assertThat(parts.get(1).attachmentUrls()).isEmpty();
        assertThat(parts.get(2).attachmentUrls()).containsExactly("https://files.example/screenshot-2.png");
        // the chat shows the message once, as it was written
        assertThat(sent.timeline()).filteredOn(entry -> TimelineEntry.USER.equals(entry.kind()))
                .extracting(TimelineEntry::text).containsOnlyOnce(pasted);
    }

    @Test
    void aPromptDevinCallsTooLongStartsTheSessionInParts() {
        devin.maxMessageChars = 3_000;
        devin.promptsHaveTheLimitToo = true;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        // one refusal, then one session: it starts with the first part and keeps its options
        assertThat(devin.refusedForLength).hasSize(1);
        assertThat(devin.sessions).hasSize(1);
        NewSession session = devin.sessions.get(0);
        assertThat(session.prompt().length()).isLessThan(3_000);
        assertThat(session.prompt()).startsWith("Triage this problem seen on OpenShift").contains("[Part 1 of ")
                .endsWith("before you act on it.]");
        assertThat(session.tags()).contains("triage-agent");
        assertThat(session.attachmentUrls()).isNotEmpty();
        // the rest of the prompt follows as messages, in order and complete
        assertThat(devin.sent).isNotEmpty().allSatisfy(part -> assertThat(part.length()).isLessThan(3_000));
        assertThat(devin.sent.get(0)).startsWith("[Part 2 of ");
        assertThat(session.prompt() + String.join("\n", devin.sent)).contains("## The problem", "## Repositories",
                TriagePrompt.RELAY_HEADING, "## Keep the person posted");
        assertThat(done.timeline()).extracting(TimelineEntry::text)
                .anyMatch(text -> text.startsWith("Devin takes a shorter prompt than the app wrote"));
    }

    @Test
    void evidenceThatCouldNotBeSentIsKeptAndCanBeSentAgainIntoTheSession() throws IOException {
        // no uploads, and Devin cannot be reached for messages while the evidence is sent
        devin.uploadError = new DevinApiException(404, "no Route matched with those values");
        devin.sendError = new DevinApiException(503, "upstream unavailable");
        inlineChunkChars = 8_000;
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage stuck = await(useCase, started.id(), t -> t.timeline().stream()
                .anyMatch(entry -> entry.text().startsWith("Sent the evidence to Devin as 0 of ")));

        // every part is kept in the triage's folder, in its order, and the session says so
        Path folder = store.folder(started.id());
        int parts = stuck.unsent().size();
        assertThat(parts).isGreaterThan(1);
        assertThat(stuck.unsent()).first().isEqualTo("unsent-evidence-1.txt");
        assertThat(stuck.unsent()).last().isEqualTo("unsent-evidence-" + parts + ".txt");
        assertThat(Files.readString(folder.resolve("unsent-evidence-1.txt"))).startsWith("Evidence part 1 of " + parts);
        assertThat(stuck.timeline()).extracting(TimelineEntry::text)
                .contains("Sent the evidence to Devin as 0 of " + parts
                        + " messages. The rest is kept on this Mac and can be sent again.")
                .anyMatch(text -> text.startsWith("Evidence part 1 of " + parts + " could not be sent: Devin answered 503"));
        assertThat(devin.sent).isEmpty();
        // it survives a restart: it is part of what is saved
        assertThat(store.loadAll().stream().filter(saved -> saved.id().equals(started.id())).findFirst())
                .hasValueSatisfying(saved -> assertThat(saved.unsent()).hasSize(parts));

        // still down: nothing is lost, and the person is told why
        assertThatThrownBy(() -> useCase.sendMissing(started.id()).block())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("503");
        assertThat(useCase.get(started.id()).block().unsent()).hasSize(parts);

        // back up, but the second message fails once: what arrived is not sent again
        devin.sendError = null;
        devin.failSendNumber = 2;
        assertThatThrownBy(() -> useCase.sendMissing(started.id()).block()).isInstanceOf(IllegalStateException.class);
        assertThat(devin.sent).hasSize(1);
        assertThat(useCase.get(started.id()).block().unsent()).hasSize(parts - 1).doesNotContain("unsent-evidence-1.txt");
        assertThat(folder.resolve("unsent-evidence-1.txt")).doesNotExist();

        DevinTriage sent = useCase.sendMissing(started.id()).block();

        assertThat(sent.unsent()).isEmpty();
        assertThat(devin.sent).hasSize(parts);
        for (int i = 0; i < parts; i++) {
            assertThat(devin.sent.get(i)).startsWith("Evidence part " + (i + 1) + " of " + parts);
        }
        assertThat(devin.sent.get(parts - 1)).endsWith(TriagePrompt.END_OF_EVIDENCE);
        try (var files = Files.list(folder)) {
            assertThat(files.map(file -> file.getFileName().toString())).noneMatch(name -> name.startsWith("unsent-"));
        }
        assertThat(sent.timeline()).extracting(TimelineEntry::text)
                .contains(parts == 2 ? "Sent the evidence message that had not reached Devin."
                        : "Sent the " + (parts - 1) + " evidence messages that had not reached Devin.");
        // and there is nothing left to send
        assertThatThrownBy(() -> useCase.sendMissing(started.id()).block())
                .isInstanceOf(IllegalStateException.class).hasMessage("All of the evidence has reached Devin.");
        await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);
    }

    @Test
    void evidenceThatArrivedLeavesNothingToSendAgain() {
        devin.uploadError = new DevinApiException(404, "no Route matched with those values");
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(done.unsent()).isEmpty();
        assertThatThrownBy(() -> useCase.sendMissing(started.id()).block())
                .isInstanceOf(IllegalStateException.class).hasMessage("All of the evidence has reached Devin.");
    }

    @Test
    void neverUploadsWhenUploadsAreSwitchedOff() {
        attachments = "off";
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.uploads).isEmpty();
        assertThat(done.delivery()).isEqualTo(DevinTriage.INLINE);
        assertThat(devin.sent).isNotEmpty();
    }

    @Test
    void aFailedSendCanBeSentAgainWithoutGatheringAgain() {
        devin.uploadErrorOnce = new DevinApiException(503, "upstream unavailable");
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage failed = await(useCase, started.id(), t -> t.stage() == TriageStage.FAILED);
        assertThat(failed.error()).contains("503");
        assertThat(failed.sessionId()).isNull();
        assertThat(devin.sessions).isEmpty();
        int commands = oc.calls.size();

        useCase.launch(started.id()).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(oc.calls).hasSize(commands);
        assertThat(checkedOut).hasSize(1);
        assertThat(devin.uploads).containsExactlyInAnyOrder(EvidenceBundle.NAME, "repo-acme__checkout-cd@release.zip",
                "screenshot-1.png");
        assertThat(done.error()).isNull();
        assertThatThrownBy(() -> useCase.launch(started.id()).block()).hasMessageContaining("already sent");
    }

    @Test
    void startsTheSessionWithBasicOptionsWhenDevinRefusesTheExtras() {
        devin.createSessionErrorOnce = new DevinApiException(422, "tags: extra fields not permitted");
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(devin.sessions).hasSize(2);
        assertThat(devin.sessions.get(1).tags()).isNull();
        assertThat(devin.sessions.get(1).maxAcuLimit()).isNull();
        assertThat(devin.sessions.get(1).structuredOutputSchema()).isNotNull();
        assertThat(devin.sessions.get(1).attachmentUrls()).hasSize(3);
        assertThat(done.timeline()).anySatisfy(entry -> assertThat(entry.text()).contains("refused the session options"));
    }

    // ── following the session ────────────────────────────────────────────────

    @Test
    void anAnswerWhileDevinSaysItIsWaitingCountsAsDone() {
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        devin.answeredWhileWaiting = true;
        devin.answer.put("root_cause", "PRICING_URL points at port 8080").put("patch",
                "diff --git a/values.yaml b/values.yaml\n--- a/values.yaml\n+++ b/values.yaml\n@@ -1 +1 @@\n-a\n+b");
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(done.stageNote()).contains("has answered");
        assertThat(useCase.patch(started.id()).block()).startsWith("diff --git").endsWith("+b\n");
    }

    @Test
    void showsDevinsPlanAndWhatItIsDoingWhileItWorks() {
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "working"},
                new String[] {"running", "working"});
        devin.working = List.of(
                progress("Reading the evidence", "in_progress", "pending"),
                progress("Reading the evidence", "in_progress", "pending"),
                progress("Checking the deploy values for uat", "done", "in_progress"));
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage working = await(useCase, started.id(), t -> t.progress() != null
                && t.progress().steps().get(1).status().equals(DevinProgress.IN_PROGRESS));

        assertThat(working.stage()).isEqualTo(TriageStage.RUNNING);
        assertThat(working.progress().steps()).extracting(DevinProgress.Step::text)
                .containsExactly("Read the evidence", "Compare the deploy values");
        assertThat(working.progress().steps().get(0).status()).isEqualTo(DevinProgress.DONE);
        assertThat(working.progress().now()).isEqualTo("Checking the deploy values for uat");
        // each step is said once, when Devin starts it, however often the session is checked
        assertThat(working.timeline()).filteredOn(entry -> entry.kind().equals(TimelineEntry.PROGRESS))
                .extracting(TimelineEntry::text).containsExactly("Read the evidence", "Compare the deploy values");
        // a report of progress is not an answer
        assertThat(SessionStage.answered(working.session())).isFalse();
        assertThat(devin.sessions.get(0).prompt()).contains("## Keep the person posted", "progress.steps");
        assertThat(devin.sessions.get(0).structuredOutputSchema().toString()).contains("progress");
    }

    @Test
    void saysWhenTheSessionWasLastCheckedAndWhenItIsCheckedNext() {
        devin.script = one("running", "working");
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();

        DevinTriage first = await(useCase, started.id(), t -> t.watching().checks() >= 1);
        assertThat(first.watching().checkedAt()).isNotNull();
        assertThat(first.watching().changedAt()).isNotNull();
        assertThat(first.watching().problem()).isNull();

        // nothing new from Devin: the checks go on and say so, and the last change stays where it was
        DevinTriage later = await(useCase, started.id(), t -> t.watching().checks() >= first.watching().checks() + 3
                && t.watching().nextCheckAt() != null);
        assertThat(later.watching().checkedAt()).isAfter(first.watching().checkedAt());
        assertThat(later.watching().changedAt()).isBefore(later.watching().checkedAt());
        assertThat(later.watching().nextCheckAt()).isAfterOrEqualTo(later.watching().checkedAt());
        assertThat(later.timeline()).hasSameSizeAs(await(useCase, started.id(), t -> true).timeline());

        // a check Devin does not answer is said, and the next one is still due
        devin.getSessionError = new DevinApiException(503, "upstream unavailable");
        DevinTriage failing = await(useCase, started.id(), t -> t.watching().problem() != null);
        assertThat(failing.watching().problem()).contains("503");
        assertThat(failing.stage()).isEqualTo(TriageStage.RUNNING);
        devin.getSessionError = null;
        await(useCase, started.id(), t -> t.watching().problem() == null && t.watching().nextCheckAt() != null);

        // a session that is over is no longer checked
        devin.script = one("exit", null);
        useCase.refresh(started.id()).block();
        DevinTriage done = await(useCase, started.id(),
                t -> t.stage() == TriageStage.DONE && t.watching().nextCheckAt() == null);
        assertThat(done.watching().checkedAt()).isNotNull();
    }

    @Test
    void tellsDevinWhenThereIsNoEvidenceAndAPictureCouldNotBeSent() {
        devin.uploadError = new DevinApiException(413, "Request Entity Too Large");
        DevinTriageUseCase useCase = useCase();
        DevinTriageRequest onlyAPicture = new DevinTriageRequest(null, "", List.of(new ImageInput("error.png",
                "data:image/png;base64," + Base64.getEncoder().encodeToString(new byte[] {(byte) 0x89, 'P', 'N', 'G'}))),
                List.of(new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null)), null,
                PlaybookChoice.generate(), null, false, false, null, List.of());

        DevinTriage started = useCase.start(onlyAPicture).block();
        await(useCase, started.id(), t -> t.session() != null);

        String prompt = devin.sessions.get(0).prompt();
        assertThat(prompt).contains("No cluster evidence comes with this session", "no MANIFEST.md",
                "## Pictures you do not have", "screenshot-1.png", "ask the person what the problem is",
                // there is no cluster to read from, but this Mac can still run a search or an HTTP call
                "ask for what only the person's machine can reach with a triage-request block",
                TriagePrompt.RELAY_HEADING, "curl -sS -i --max-time 20");
        assertThat(prompt).doesNotContain("see the attached screenshots", "oc logs <pod>");
    }

    @Test
    void doesNotTellDevinToAskWhenThisMacRunsNothingForIt() {
        shell = "off";
        DevinTriageUseCase useCase = useCase();
        DevinTriageRequest codeOnly = new DevinTriageRequest(null, "The build fails", List.of(),
                List.of(new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null)), null,
                PlaybookChoice.generate(), null, false, false, null, List.of());

        DevinTriage started = useCase.start(codeOnly).block();
        await(useCase, started.id(), t -> t.session() != null);

        // no namespace, and shell commands are switched off: there is nothing to ask for
        assertThat(devin.sessions.get(0).prompt()).contains("Work from the description and the repositories.")
                .doesNotContain("triage-request", TriagePrompt.RELAY_HEADING);
        assertThat(useCase.status(false).block().shellCommands()).isFalse();
    }

    private ObjectNode progress(String now, String first, String second) {
        ObjectNode output = mapper.createObjectNode().put("summary", "").put("root_cause", "");
        ObjectNode progress = output.putObject("progress").put("now", now);
        progress.putArray("steps").addObject().put("text", "Read the evidence").put("status", first);
        progress.withArray("steps").addObject().put("text", "Compare the deploy values").put("status", second);
        return output;
    }

    @Test
    void readsALongConversationPageByPageAndEachMessageOnce() {
        for (int i = 1; i <= 5; i++) {
            devin.messages.add(new DevinMessage("m" + i, "devin", "Step " + i, 1_700_000_000 + i));
        }
        devin.pageSize = 2;
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "working"},
                new String[] {"running", "finished"});
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE);

        assertThat(done.timeline().stream().filter(entry -> entry.kind().equals(TimelineEntry.DEVIN))
                .map(TimelineEntry::text)).containsExactly("Step 1", "Step 2", "Step 3", "Step 4", "Step 5");
        // later checks start after the last full page instead of from the beginning
        assertThat(done.messagesAfter()).isEqualTo("4");
        assertThat(devin.messageCursors.subList(3, devin.messageCursors.size())).containsOnly("4");
    }

    // ── more evidence after the start ────────────────────────────────────────

    private static final String ASKS = """
            The crash log is cut off. I need more:

            ```triage-request
            oc logs checkout-7d9f8-abcde -c app --previous --tail 50
            oc get secret db-credentials -o yaml
            oc delete pod checkout-7d9f8-abcde
            oc get pods -n payments
            ```
            """;

    @Test
    void runsWhatDevinAsksForOnceTheUserApproves() {
        devin.messages.add(new DevinMessage("q1", "devin", ASKS, 1_700_000_000));
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();

        DevinTriage asked = await(useCase, started.id(), t -> t.hasPendingRequest());
        assertThat(asked.stage()).isEqualTo(TriageStage.NEEDS_YOU);
        assertThat(asked.stageNote()).contains("asked for more");
        EvidenceRequest request = asked.requests().get(0);
        assertThat(request.askedBy()).isEqualTo(EvidenceRequest.DEVIN);
        assertThat(request.commands()).extracting(EvidenceRequest.Command::allowed)
                .containsExactly(true, false, false, true);
        assertThat(request.commands().get(1).reason()).contains("secrets");
        assertThat(request.commands().get(2).reason()).contains("not allowed");
        // the namespace and cluster of the triage are filled in; another namespace is out of scope
        assertThat(request.commands().get(0).args()).contains("-n", "checkout", "--context", "uat-east");
        assertThat(request.commands()).extracting(EvidenceRequest.Command::inScope)
                .containsExactly(true, true, true, false);
        int before = oc.calls.size();
        assertThat(devin.sent).isEmpty();

        devin.restart(one("running", "finished"));
        useCase.approve(started.id(), request.id()).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        List<List<String>> ran = oc.calls.subList(before, oc.calls.size());
        assertThat(ran).hasSize(2);
        assertThat(ran.get(0)).contains("logs", "checkout-7d9f8-abcde", "-c", "app", "--previous", "--tail=50", "-n",
                "checkout", "--context", "uat-east");
        assertThat(ran.get(1)).contains("get", "pods", "-n", "payments", "--context", "uat-east");
        assertThat(devin.sent).hasSize(1);
        assertThat(devin.sent.get(0)).contains("Here is the output you asked for", "$ oc logs checkout-7d9f8-abcde",
                "Connection refused", "Not run: `oc delete pod checkout-7d9f8-abcde`",
                "Not run: `oc get secret db-credentials -o yaml`").doesNotContain("sk_live_secret");
        assertThat(done.requests().get(0).commands().get(0).file()).startsWith("more-1-01-logs");
        assertThat(done.evidence()).anySatisfy(item -> assertThat(item.name()).startsWith("more-1-01-logs"));
        assertThatThrownBy(() -> useCase.approve(started.id(), request.id()).block())
                .hasMessageContaining("already handled");
    }

    @Test
    void autoCollectRunsRequestsInTheSameNamespaceWithoutAsking() {
        devin.messages.add(new DevinMessage("q1", "devin", "```triage-request\noc describe pod redis-0\n```",
                1_700_000_000));
        devin.messages.add(new DevinMessage("q2", "devin", "```triage-request\noc get pods -A\n```", 1_700_000_001));
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate(), "checkout", "checkout", true))
                .block();
        DevinTriage after = await(useCase, started.id(), t -> t.requests().size() == 2
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT && t.stage() == TriageStage.NEEDS_YOU);

        assertThat(after.autoCollect()).isTrue();
        assertThat(devin.sent).hasSize(1);
        // the person is not told to approve what runs by itself
        assertThat(after.timeline().stream().filter(entry -> entry.text().contains("Approve or decline"))).hasSize(1);
        assertThat(devin.sent.get(0)).contains("$ oc describe pod redis-0 -n checkout --context uat-east");
        // every namespace is more than the triage is about: that one waits for the user
        assertThat(after.requests().get(1).status()).isEqualTo(EvidenceRequest.Status.PENDING);
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("-A"));

        DevinTriage off = useCase.autoCollect(started.id(), false).block();
        assertThat(off.autoCollect()).isFalse();
    }

    @Test
    void aRequestWhereNothingCanRunIsAnsweredWithoutThePerson() {
        devin.messages.add(new DevinMessage("q1", "devin",
                "```triage-request\noc exec checkout-1 -- env\noc get secret db -o yaml\n```", 1_700_000_000));
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.RUNNING);
        int before = oc.calls.size();

        DevinTriage after = await(useCase, started.id(), t -> t.requests().size() == 1
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        // nothing ran, the person was never asked, and Devin knows why
        assertThat(oc.calls).hasSize(before);
        assertThat(after.timeline()).noneSatisfy(entry -> assertThat(entry.text()).contains("Approve or decline"));
        assertThat(after.requests().get(0).note()).isEqualTo("Nothing was run. Devin was told why.");
        assertThat(devin.sent).hasSize(1);
        assertThat(devin.sent.get(0)).startsWith("None of the commands you asked for can run")
                .contains("Not run: `oc exec checkout-1 -- env`", "Not run: `oc get secret db -o yaml`", "rollout history");
    }

    @Test
    void decliningTellsDevinToCarryOn() {
        devin.messages.add(new DevinMessage("q1", "devin", ASKS, 1_700_000_000));
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage asked = await(useCase, started.id(), t -> t.hasPendingRequest());
        int before = oc.calls.size();

        DevinTriage declined = useCase.decline(started.id(), asked.requests().get(0).id()).block();

        assertThat(declined.requests().get(0).status()).isEqualTo(EvidenceRequest.Status.DECLINED);
        assertThat(oc.calls).hasSize(before);
        assertThat(devin.sent).hasSize(1);
        assertThat(devin.sent.get(0)).contains("decided not to run");
    }

    @Test
    void theUserCanSendMoreClusterOutputThemselves() {
        devin.script = one("running", "working");
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.RUNNING);

        useCase.collect(started.id(), List.of("oc get hpa", "describe node worker-1", "")).block();
        DevinTriage sent = await(useCase, started.id(), t -> t.requests().size() == 1
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        assertThat(sent.requests().get(0).askedBy()).isEqualTo(EvidenceRequest.USER);
        assertThat(devin.sent.get(0)).contains("added by the person", "$ oc get hpa -n checkout --context uat-east",
                "$ oc describe node worker-1");
        assertThatThrownBy(() -> useCase.collect(started.id(), List.of("oc exec checkout-1 -- env")).block())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.collect(started.id(), List.of()).block())
                .hasMessageContaining("at least one command");
    }

    @Test
    void longOutputIsAlsoAttachedInFull() {
        oc.longLogs = true;
        devin.script = one("running", "working");
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.RUNNING);

        useCase.collect(started.id(), List.of("oc logs redis-0 --tail 2000")).block();
        DevinTriage sent = await(useCase, started.id(), t -> t.requests().size() == 1
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        FakeDevin.Sent message = devin.sentWithFiles.get(0);
        assertThat(message.message().length()).isLessThan(DevinTriageUseCase.ANSWER_CHARS);
        assertThat(message.message()).contains("the full output is attached as more-evidence-1.zip", "last line");
        assertThat(message.attachmentUrls()).containsExactly("https://files.example/more-evidence-1.zip");
        assertThat(sent.evidence()).anySatisfy(item -> assertThat(item.name()).isEqualTo("more-evidence-1.zip"));
    }

    @Test
    void productionAlwaysStopsForReviewAndAlwaysAsks() {
        devin.messages.add(new DevinMessage("q1", "devin", "```triage-request\noc describe pod redis-0\n```",
                1_700_000_000));
        devin.script = List.of(new String[] {"running", "working"}, new String[] {"running", "waiting_for_user"});
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate(), "checkout-prod", "checkout",
                true)).block();
        DevinTriage review = await(useCase, started.id(), t -> t.stage() == TriageStage.REVIEW);

        assertThat(review.guard()).contains("checkout-prod", "looks like production");
        assertThat(review.autoCollect()).isFalse();
        assertThat(devin.uploads).isEmpty();
        assertThatThrownBy(() -> useCase.autoCollect(started.id(), true).block())
                .hasMessageContaining("looks like production");

        useCase.launch(started.id()).block();
        DevinTriage asked = await(useCase, started.id(), t -> t.hasPendingRequest());
        assertThat(asked.requests().get(0).status()).isEqualTo(EvidenceRequest.Status.PENDING);
        assertThat(devin.sent).isEmpty();
        // the switch for other commands is refused for the same reason
        assertThatThrownBy(() -> useCase.autoRun(started.id(), true).block())
                .hasMessageContaining("looks like production");
        assertThat(useCase.get(started.id()).block().autoRun()).isFalse();
    }

    // ── any command, not only oc ─────────────────────────────────────────────

    private static DevinMessage asks(String eventId, String... lines) {
        return new DevinMessage(eventId, "devin", "I need to see more.\n\n```triage-request\n"
                + String.join("\n", lines) + "\n```", 1_700_000_000);
    }

    private static final List<String[]> WAITING = List.of(new String[] {"running", "working"},
            new String[] {"running", "waiting_for_user"});

    @Test
    void runsAShellCommandDevinAsksForInTheWorkspaceOnceTheUserApproves() throws IOException {
        devin.messages.add(asks("q1", "grep -rn PRICING_URL checkout-cd/k8s-cd | head -5",
                "oc logs checkout-7d9f8-abcde -c app --tail 20", "oc delete pod checkout-7d9f8-abcde"));
        devin.script = WAITING;
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate(), "checkout", "checkout", true))
                .block();

        // auto-collect is on, but it is about oc commands: the shell command makes the whole request wait
        DevinTriage asked = await(useCase, started.id(), t -> t.hasPendingRequest());
        assertThat(asked.stage()).isEqualTo(TriageStage.NEEDS_YOU);
        assertThat(asked.stageNote()).isEqualTo("Devin asked for more from this Mac. Approve or decline it.");
        EvidenceRequest request = asked.requests().get(0);
        assertThat(request.commands()).extracting(EvidenceRequest.Command::kind).containsExactly("shell", "oc", "oc");
        assertThat(request.commands()).extracting(EvidenceRequest.Command::allowed).containsExactly(true, true, false);
        assertThat(request.commands()).extracting(EvidenceRequest.Command::risk).containsExactly("ask", "ask", null);
        assertThat(request.commands().get(0).riskReason()).isEqualTo("It runs a command on your Mac");
        assertThat(asked.runsWithoutAsking(request)).isFalse();
        assertThat(devin.sent).isEmpty();
        assertThat(Files.list(store.folder(started.id())).map(file -> file.getFileName().toString()))
                .noneMatch(name -> name.startsWith("more-"));

        devin.restart(one("running", "finished"));
        useCase.approve(started.id(), request.id()).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        assertThat(devin.sent).hasSize(1);
        assertThat(devin.sent.get(0)).startsWith("Here is the output you asked for (run on the person's machine; "
                + "credentials are masked as [redacted]).")
                .contains("$ grep -rn PRICING_URL checkout-cd/k8s-cd | head -5",
                        "checkout-cd/k8s-cd/releases/test/uat/east/values.yaml:4:  PRICING_URL: http://pricing:8081",
                        "$ oc logs checkout-7d9f8-abcde", "Not run: `oc delete pod checkout-7d9f8-abcde`")
                .containsPattern("\\[exit code 0, \\d+\\.\\d s]");
        EvidenceRequest.Command ran = done.requests().get(0).commands().get(0);
        assertThat(ran.file()).isEqualTo("more-1-01-grep-PRICING_URL-k8s-cd.txt");
        assertThat(ran.ok()).isTrue();
        assertThat(done.requests().get(0).commands().get(1).file()).startsWith("more-1-02-logs");
        assertThat(done.evidence()).filteredOn(item -> item.name().equals(ran.file())).singleElement()
                .satisfies(item -> {
                    assertThat(item.kind()).isEqualTo(EvidenceItem.Kind.COMMAND);
                    assertThat(item.command()).isEqualTo("grep -rn PRICING_URL checkout-cd/k8s-cd | head -5");
                });
        assertThat(done.timeline()).extracting(TimelineEntry::text)
                .contains("Running 2 commands Devin asked for.", "Sent the output of 2 commands to Devin.");
    }

    @Test
    void autoRunRunsOrdinaryCommandsWithoutAskingButNeverTheOnesThatAlwaysAsk() {
        redactPatterns = List.of("ACC-[0-9]{8}");
        devin.messages.add(asks("q1", "ls checkout-cd"));
        devin.messages.add(asks("q2", "rm -rf checkout-cd/node_modules"));
        devin.script = WAITING;
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();

        // off to begin with: both wait for the person
        DevinTriage asked = await(useCase, started.id(), t -> t.requests().size() == 2 && t.stage() == TriageStage.NEEDS_YOU);
        assertThat(asked.autoRun()).isFalse();
        assertThat(asked.requests()).extracting(EvidenceRequest::status)
                .containsExactly(EvidenceRequest.Status.PENDING, EvidenceRequest.Status.PENDING);
        assertThat(asked.requests().get(1).commands().get(0)).satisfies(command -> {
            assertThat(command.alwaysAsks()).isTrue();
            assertThat(command.riskReason()).isEqualTo("It deletes files");
        });

        // switching it on runs what was waiting only for the switch
        DevinTriage on = useCase.autoRun(started.id(), true).block();
        assertThat(on.autoRun()).isTrue();
        await(useCase, started.id(), t -> t.requests().get(0).status() == EvidenceRequest.Status.SENT);
        assertThat(devin.sent).hasSize(1);
        assertThat(devin.sent.get(0)).contains("$ ls checkout-cd", "k8s-cd", "tls.key");

        // and what Devin asks for from then on runs as it arrives, with credentials masked
        devin.messages.add(asks("q3", "cat checkout-cd/k8s-cd/releases/test/uat/east/values.yaml"));
        DevinTriage after = await(useCase, started.id(), t -> t.requests().size() == 3
                && t.requests().get(2).status() == EvidenceRequest.Status.SENT);
        assertThat(devin.sent).hasSize(2);
        assertThat(devin.sent.get(1)).contains("PRICING_URL: http://pricing:8081", "DB_PASSWORD: [redacted]",
                "ACCOUNT: [redacted]").doesNotContain("hunter2hunter2", "ACC-12345678");
        assertThat(after.timeline()).extracting(TimelineEntry::text)
                .contains("Running 1 command Devin asked for (auto-run).");

        // deleting always waits for the person, whatever is switched on
        assertThat(after.requests().get(1).status()).isEqualTo(EvidenceRequest.Status.PENDING);
        assertThat(after.runsWithoutAsking(after.requests().get(1))).isFalse();
        assertThat(cdRepo.resolve("node_modules/x/index.js")).exists();
        assertThat(useCase.autoRun(started.id(), false).block().autoRun()).isFalse();
    }

    @Test
    void aRequestRunsWithoutAskingOnlyWhenASwitchCoversEveryCommandInIt() {
        devin.messages.add(asks("q1", "oc describe pod checkout-7d9f8-abcde", "ls checkout-cd"));
        devin.script = WAITING;
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate(), "checkout", "checkout", true))
                .block();
        DevinTriage asked = await(useCase, started.id(), t -> t.hasPendingRequest());

        // auto-collect covers the oc command, nothing covers the other: the request waits as a whole
        assertThat(asked.autoCollect()).isTrue();
        assertThat(asked.requests().get(0).status()).isEqualTo(EvidenceRequest.Status.PENDING);
        assertThat(devin.sent).isEmpty();

        useCase.autoRun(started.id(), true).block();
        DevinTriage sent = await(useCase, started.id(),
                t -> t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        assertThat(devin.sent.get(0)).contains("$ oc describe pod checkout-7d9f8-abcde -n checkout", "$ ls checkout-cd");
        assertThat(sent.timeline()).extracting(TimelineEntry::text)
                .contains("Running 2 commands Devin asked for (auto-collect and auto-run).");
    }

    @Test
    void whenShellCommandsAreSwitchedOffDevinIsToldAndNothingRuns() {
        shell = "off";
        devin.messages.add(asks("q1", "ls checkout-cd", "oc get pods | grep checkout"));
        devin.script = WAITING;
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();

        DevinTriage after = await(useCase, started.id(), t -> t.requests().size() == 1
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        // the person was never asked: nothing in the request could run
        assertThat(after.requests().get(0).commands()).extracting(EvidenceRequest.Command::allowed)
                .containsExactly(false, false);
        assertThat(after.timeline()).noneSatisfy(entry -> assertThat(entry.text()).contains("Approve or decline"));
        assertThat(devin.sent).hasSize(1);
        assertThat(devin.sent.get(0)).startsWith("None of the commands you asked for can run")
                .contains("Not run: `ls checkout-cd`. Running commands in a shell is switched off",
                        "Not run: `oc get pods | grep checkout`");
        // Devin was not offered them either, only read-only oc commands
        assertThat(devin.sessions.get(0).prompt()).contains(TriagePrompt.RELAY_HEADING, "oc logs <pod>")
                .doesNotContain("curl -sS", "Shell commands");
        assertThatThrownBy(() -> useCase.autoRun(started.id(), true).block())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("switched off");
        assertThatThrownBy(() -> useCase.collect(started.id(), List.of("ls")).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("switched off");
    }

    @Test
    void theUserCanRunAnyCommandThemselvesAndTypingItIsTheApproval() throws IOException {
        devin.script = one("running", "working");
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.RUNNING);
        Files.writeString(workspaceDir.resolve("scratch.txt"), "x");

        // one that always asks when Devin asks for it, one plain, and an oc command written without oc
        useCase.collect(started.id(), List.of("rm -f scratch.txt", "$ pwd", "get hpa", "# a note", "pwd")).block();
        DevinTriage sent = await(useCase, started.id(), t -> t.requests().size() == 1
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        EvidenceRequest request = sent.requests().get(0);
        assertThat(request.askedBy()).isEqualTo(EvidenceRequest.USER);
        assertThat(request.commands()).extracting(EvidenceRequest.Command::line)
                .containsExactly("rm -f scratch.txt", "pwd", "oc get hpa");
        assertThat(request.commands()).extracting(EvidenceRequest.Command::kind).containsExactly("shell", "shell", "oc");
        assertThat(request.commands().get(0).alwaysAsks()).isTrue();
        assertThat(request.commands()).allSatisfy(command -> assertThat(command.file()).isNotNull());
        assertThat(workspaceDir.resolve("scratch.txt")).doesNotExist();
        assertThat(devin.sent.get(0)).startsWith("More output from the person's machine, added by the person (run on "
                + "the person's machine;")
                .contains("$ rm -f scratch.txt", workspaceDir.toRealPath().toString(),
                        "$ oc get hpa -n checkout --context uat-east");
        assertThat(sent.timeline()).extracting(TimelineEntry::text).contains("Running 3 commands you asked for.");
    }

    @Test
    void aShellCommandThatRunsTooLongIsStoppedAndDevinIsTold() {
        commandTimeout = Duration.ofSeconds(1);
        devin.script = one("running", "working");
        DevinTriageUseCase useCase = useCase();
        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        await(useCase, started.id(), t -> t.stage() == TriageStage.RUNNING);

        useCase.collect(started.id(), List.of("echo started; sleep 30; echo never-printed")).block();
        DevinTriage sent = await(useCase, started.id(), t -> t.requests().size() == 1
                && t.requests().get(0).status() == EvidenceRequest.Status.SENT);

        assertThat(devin.sent.get(0)).contains("\nstarted\n", "[stopped: still running after 1 seconds]")
                .doesNotContain("\nnever-printed", "exit code");
        assertThat(sent.requests().get(0).commands().get(0).ok()).isFalse();
    }

    // ── set-up ───────────────────────────────────────────────────────────────

    @Test
    void checksEverythingTheFlowDependsOn() {
        DevinTriageUseCase useCase = useCase();

        List<DevinCheck> checks = useCase.checks(true).block();

        assertThat(checks).extracting(DevinCheck::id).containsExactly("settings", "connect", "uploads", "playbooks",
                "oc", "git");
        assertThat(checks).extracting(DevinCheck::state).containsOnly(DevinCheck.OK);
        assertThat(devin.uploads).containsExactly("triage-agent-upload-check.txt");

        // nothing is sent to Devin unless asked: the upload is then simply not known yet
        assertThat(useCase.checks(false).block()).filteredOn(check -> check.id().equals("uploads")).first()
                .satisfies(check -> assertThat(check.state()).isEqualTo(DevinCheck.UNTESTED));
        assertThat(devin.uploads).hasSize(1);

        // a gateway that routes only sessions and messages: the flow still works, in its lesser form
        devin.uploadError = new DevinApiException(404, "no Route matched");
        devin.listPlaybooksError = new DevinApiException(404, "no Route matched");
        checks = useCase.checks(true).block();
        assertThat(checks).filteredOn(check -> check.id().equals("uploads") || check.id().equals("playbooks"))
                .allSatisfy(check -> assertThat(check.state()).isEqualTo(DevinCheck.WARNING));
        assertThat(checks).filteredOn(check -> check.id().equals("uploads")).first()
                .satisfies(check -> assertThat(check.detail()).contains("as messages instead"));

        // nothing gets through: say why, and do not try the rest of Devin
        devin.checkError = new DevinApiException(0, "Java does not trust the server's certificate.");
        oc.expired = true;
        checks = useCase.checks(true).block();
        assertThat(checks).extracting(DevinCheck::id).containsExactly("settings", "connect", "oc", "git");
        assertThat(checks.get(1).state()).isEqualTo(DevinCheck.FAILED);
        assertThat(checks.get(1).detail()).contains("certificate");
        assertThat(checks.get(2).state()).isEqualTo(DevinCheck.FAILED);
        assertThat(checks.get(2).detail()).contains("oc login");
    }

    @Test
    void readsTheEnvironmentsOfADeployRepositoryAndFindsTheirClusterLogin() {
        DevinTriageUseCase useCase = useCase();

        List<DeployEnvironment> environments = useCase.environments("acme/checkout-cd").block();

        assertThat(environments).extracting(DeployEnvironment::label)
                .containsExactly("prod / Prod / west", "test / uat / east");
        DeployEnvironment uat = environments.get(1);
        assertThat(uat.namespace()).isEqualTo("checkout");
        assertThat(uat.clusterUrl()).isEqualTo("east.example.test");
        assertThat(uat.valuesFile()).isEqualTo("k8s-cd/releases/test/uat/east/values.yaml");
        assertThat(uat.context()).isEqualTo("uat-east");
        // quoted values and trailing comments are read; a cluster with no login on this Mac has no context
        assertThat(environments.get(0).namespace()).isEqualTo("checkout-prod");
        assertThat(environments.get(0).clusterUrl()).isEqualTo("west.example.test");
        assertThat(environments.get(0).context()).isNull();
        assertThat(useCase.environments("no-such-repo").block()).isEmpty();
        assertThat(useCase.environments("../outside").block()).isEmpty();
    }

    private static List<String[]> one(String status, String detail) {
        List<String[]> steps = new ArrayList<>();
        steps.add(new String[] {status, detail});
        return steps;
    }

    /** Answers like a cluster with a crashing deployment and a crashing dependency; can pretend the login expired. */
    static class FakeOc implements OcCliPort {
        final List<List<String>> calls = new CopyOnWriteArrayList<>();
        volatile boolean expired;
        volatile boolean longLogs;
        volatile List<String> rows = POD_ROWS;

        @Override
        public Optional<String> binary() {
            return Optional.of("/usr/local/bin/oc");
        }

        @Override
        public Mono<OcResult> run(List<String> args, Duration timeout) {
            String verb = args.get(0);
            if (verb.equals("version")) {
                return ok("{\"releaseClientVersion\":\"4.16.0\"}");
            }
            if (verb.equals("config")) {
                return ok("""
                        {"current-context":"uat-east",
                         "clusters":[{"name":"east","cluster":{"server":"https://api.east.example.test:6443"}}],
                         "contexts":[{"name":"uat-east","context":{"cluster":"east","namespace":"checkout"}}]}""");
            }
            if (expired) {
                calls.add(new ArrayList<>(args));
                return Mono.just(new OcResult(1, "", "error: You must be logged in to the server (Unauthorized)",
                        false, false));
            }
            if (verb.equals("whoami")) {
                return ok("developer");
            }
            calls.add(new ArrayList<>(args));
            String kind = args.size() > 1 ? args.get(1) : "";
            String name = args.size() > 2 ? args.get(2) : "";
            if (verb.equals("get") && kind.equals("pods") && args.stream().anyMatch(a -> a.startsWith("custom-columns="))) {
                int selector = args.indexOf("-l");
                String label = selector < 0 ? null : args.get(selector + 1);
                String prefix = label == null ? "" : label.startsWith("app=checkout") ? "checkout-"
                        : label.equals("app=db") ? "db-" : "no-such-";
                return ok(String.join("\n", rows.stream().filter(row -> row.startsWith(prefix)).toList()));
            }
            if (verb.equals("get") && kind.equals("deployment") && name.equals("checkout")) {
                return ok(DEPLOYMENT);
            }
            if (verb.equals("get") && kind.equals("statefulset") && name.equals("db")) {
                return ok(STATEFULSET);
            }
            if (verb.equals("get") && List.of("deployment", "statefulset", "deploymentconfig", "daemonset").contains(kind)
                    && !name.startsWith("-")) {
                return Mono.just(new OcResult(1, "", "Error from server (NotFound): " + kind + " \"" + name
                        + "\" not found", false, false));
            }
            if (verb.equals("get") && kind.equals("configmap") && !name.startsWith("-")) {
                return ok("apiVersion: v1\nkind: ConfigMap\ndata:\n  PRICING_URL: http://pricing:8080\n"
                        + "  API_TOKEN: abcdefgh12345678\n");
            }
            if (verb.equals("logs")) {
                String lines = "2026-01-01T10:00:00Z ERROR Connection refused: pricing:8080\nAPI_KEY=sk_live_secret\n";
                if (longLogs) {
                    lines = ("2026-01-01T10:00:00Z INFO " + "x".repeat(200) + "\n").repeat(400) + lines + "last line\n";
                }
                return ok(lines);
            }
            return ok("some output for " + String.join(" ", args));
        }

        private static Mono<OcResult> ok(String out) {
            return Mono.just(new OcResult(0, out, "", false, false));
        }
    }
}
