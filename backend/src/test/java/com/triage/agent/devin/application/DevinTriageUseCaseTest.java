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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.triage.agent.cluster.application.ClusterUseCase;
import com.triage.agent.cluster.domain.OcResult;
import com.triage.agent.cluster.ports.outbound.OcCliPort;
import com.triage.agent.devin.adapters.outbound.FileTriageStoreAdapter;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.ClusterTarget;
import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.EvidenceBundle;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.ImageInput;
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
             "spec":{"selector":{"matchLabels":{"app":"checkout","tier":"web"}}}}""";
    private static final String PODS = """
            {"items":[
              {"metadata":{"name":"checkout-1"},"status":{"phase":"Running",
                "containerStatuses":[{"ready":false,"restartCount":4}]}},
              {"metadata":{"name":"checkout-2"},"status":{"phase":"Running",
                "containerStatuses":[{"ready":true,"restartCount":0}]}}]}""";

    @TempDir
    Path home;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private FakeOc oc;
    private FakeDevin devin;
    private FileTriageStoreAdapter store;
    private Path cdRepo;
    private final List<RepoTarget> checkedOut = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        oc = new FakeOc();
        devin = new FakeDevin();
        store = new FileTriageStoreAdapter(home.toString(), mapper);
        cdRepo = Files.createDirectories(home.resolve("cd-source"));
        Files.createDirectories(cdRepo.resolve("k8s-cd/releases/test/uat/east"));
        Files.writeString(cdRepo.resolve("k8s-cd/releases/test/uat/east/values.yaml"),
                "namespace: checkout\nenv:\n  PRICING_URL: http://pricing:8081\n  DB_PASSWORD: hunter2hunter2\n");
        Files.writeString(cdRepo.resolve("tls.key"), "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----\n");
        Files.createDirectories(cdRepo.resolve(".git"));
        Files.writeString(cdRepo.resolve(".git/config"), "[core]\n");
        Files.createDirectories(cdRepo.resolve("node_modules/x"));
        Files.writeString(cdRepo.resolve("node_modules/x/index.js"), "x");
    }

    private DevinTriageUseCase useCase() {
        DevinProperties properties = new DevinProperties("https://devin.example", "org-1", "tok", null,
                Duration.ofSeconds(5), null, null, new DevinProperties.Poll(Duration.ofMillis(20),
                        Duration.ofMillis(50), 3), List.of("triage-agent"), 25);
        RepoSourcePort repos = (repo, workDir) -> {
            checkedOut.add(repo);
            return Mono.just(cdRepo);
        };
        return new DevinTriageUseCase(devin, repos, store, new ClusterUseCase(oc, mapper, 30, 20000), properties,
                mapper, Clock.systemUTC());
    }

    private static DevinTriageRequest request(boolean review, PlaybookChoice playbook) {
        return new DevinTriageRequest(null, "Checkout pods crash on start in UAT since this morning",
                List.of(new ImageInput("error.png", "data:image/png;base64,"
                        + Base64.getEncoder().encodeToString(new byte[] {(byte) 0x89, 'P', 'N', 'G'}))),
                List.of(new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null),
                        new RepoTarget("acme/checkout-cd", "release", RepoTarget.Role.DEPLOY, false, null)),
                new ClusterTarget("uat-east", "checkout", "checkout", "2h"), playbook, null, review);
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

    @Test
    void gathersEvidenceUploadsItAndFollowsTheSessionToTheEnd() throws IOException {
        DevinTriageUseCase useCase = useCase();

        DevinTriage started = useCase.start(request(false, PlaybookChoice.generate())).block();
        DevinTriage done = await(useCase, started.id(), t -> t.stage() == TriageStage.DONE
                && t.session().structuredOutput() != null);

        // cluster evidence: through the read-only policy, scoped to the namespace and context, logs of the crashed run too
        assertThat(oc.calls).allSatisfy(args -> assertThat(args).contains("-n", "checkout", "--context", "uat-east"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("get", "pods", "-l", "app=checkout,tier=web"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("logs", "checkout-1", "--previous"));
        assertThat(oc.calls).noneSatisfy(args -> assertThat(args).contains("logs", "checkout-2", "--previous"));
        assertThat(oc.calls).anySatisfy(args -> assertThat(args).contains("--since", "2h"));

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
                "repo-acme__checkout-cd@release.zip", "acme/checkout-cd (deploy repository, branch release)");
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
            String logs = zip.stream().filter(e -> e.getName().contains("logs-previous-checkout-1")).findFirst()
                    .map(e -> read(zip, e)).orElseThrow();
            assertThat(logs).startsWith("$ oc logs checkout-1").doesNotContain("sk_live_secret");
        }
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
                EvidenceItem.Kind.REPOSITORY, EvidenceItem.Kind.IMAGE, EvidenceItem.Kind.MANIFEST);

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

        assertThatThrownBy(() -> useCase.start(new DevinTriageRequest(null, "", List.of(), List.of(), null, null,
                null, false)).block()).hasMessageContaining("Describe the problem");
        assertThatThrownBy(() -> useCase.start(new DevinTriageRequest(null, "broken", List.of(),
                List.of(new RepoTarget("not a repo", null, null, true, null)), null, null, null, false)).block())
                .hasMessageContaining("owner/name");
    }

    private static List<String[]> one(String status, String detail) {
        List<String[]> steps = new ArrayList<>();
        steps.add(new String[] {status, detail});
        return steps;
    }

    /** Answers like a cluster with one crashing pod; can pretend the login expired. */
    static class FakeOc implements OcCliPort {
        final List<List<String>> calls = new CopyOnWriteArrayList<>();
        volatile boolean expired;

        @Override
        public Optional<String> binary() {
            return Optional.of("/usr/local/bin/oc");
        }

        @Override
        public Mono<OcResult> run(List<String> args, Duration timeout) {
            calls.add(new ArrayList<>(args));
            if (expired) {
                return Mono.just(new OcResult(1, "", "error: You must be logged in to the server (Unauthorized)",
                        false, false));
            }
            String verb = args.get(0);
            String out;
            if (verb.equals("get") && args.get(1).equals("deployment")) {
                out = DEPLOYMENT;
            } else if (verb.equals("get") && args.get(1).equals("pods") && args.contains("json")) {
                out = PODS;
            } else if (verb.equals("logs")) {
                out = "2026-01-01T10:00:00Z ERROR Connection refused: pricing:8080\nAPI_KEY=sk_live_secret\n";
            } else {
                out = "some output for " + String.join(" ", args);
            }
            return Mono.just(new OcResult(0, out, "", false, false));
        }
    }
}
