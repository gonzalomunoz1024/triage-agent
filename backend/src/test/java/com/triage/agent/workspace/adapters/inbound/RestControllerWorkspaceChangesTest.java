package com.triage.agent.workspace.adapters.inbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.http.codec.json.Jackson2JsonEncoder;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.shared.ProcessRunner;
import com.triage.agent.workspace.adapters.outbound.ProcessGitCliAdapter;
import com.triage.agent.workspace.application.WorkspaceChanges;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import reactor.core.publisher.Mono;

/**
 * {@code GET /v1/workspace/changes} as the page meets it: the parameters as a browser sends them,
 * and the answer written the way the app writes JSON, which leaves out what is null unless told
 * otherwise. The page reads every field of this answer, so every field has to be there.
 */
class RestControllerWorkspaceChangesTest {

    @TempDir
    Path temp;

    private Path repo;
    private WebTestClient web;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        repo = Files.createDirectories(workspace.resolve("checkout"));
        git(repo, "init", "-q", "-b", "main");
        Files.writeString(repo.resolve("app.yaml"), "name: demo\nreplicas: 1\n");
        git(repo, "add", "-A");
        git(repo, "-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-q", "-m", "First commit");

        WorkspaceChanges changes = new WorkspaceChanges(new FolderOnly(workspace), new ProcessGitCliAdapter(""));
        // the same setting as spring.jackson.default-property-inclusion in application.yml
        ObjectMapper asTheAppWrites = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        web = WebTestClient.bindToController(new RestControllerWorkspaceAdapter(null, null, changes, null))
                .httpMessageCodecs(codecs -> codecs.defaultCodecs().jackson2JsonEncoder(new Jackson2JsonEncoder(asTheAppWrites)))
                .configureClient().responseTimeout(Duration.ofSeconds(60))
                .build();
    }

    @Test
    void writesEveryFieldOfAChangedFile() throws Exception {
        Files.writeString(repo.resolve("app.yaml"), "name: demo\nreplicas: 2\n");

        JsonNode answer = get("/v1/workspace/changes?repo=checkout");

        assertThat(fields(answer)).containsExactly("repos");
        JsonNode checkout = answer.get("repos").get(0);
        assertThat(fields(checkout)).containsExactly("name", "branch", "commit", "upstream", "ahead", "files", "additions",
                "deletions", "truncated", "unpushed", "ownBranch", "problem");
        assertThat(checkout.get("unpushed").asInt()).isZero();
        assertThat(checkout.get("ownBranch").isBoolean()).isTrue();
        assertThat(checkout.get("ownBranch").asBoolean()).isFalse();
        assertThat(checkout.get("name").asText()).isEqualTo("checkout");
        assertThat(checkout.get("branch").asText()).isEqualTo("main");
        assertThat(checkout.get("commit").asText()).matches("[0-9a-f]{7}");
        assertThat(checkout.get("upstream").isNull()).isTrue();
        assertThat(checkout.get("ahead").isNull()).isTrue();
        assertThat(checkout.get("additions").asInt()).isEqualTo(1);
        assertThat(checkout.get("deletions").asInt()).isEqualTo(1);
        assertThat(checkout.get("truncated").isBoolean()).isTrue();
        assertThat(checkout.get("problem").isNull()).isTrue();
        JsonNode file = checkout.get("files").get(0);
        assertThat(fields(file)).containsExactly("path", "from", "status", "additions", "deletions", "binary", "diff", "truncated");
        assertThat(file.get("path").asText()).isEqualTo("app.yaml");
        assertThat(file.get("from").isNull()).isTrue();
        assertThat(file.get("status").asText()).isEqualTo("modified");
        assertThat(file.get("additions").asInt()).isEqualTo(1);
        assertThat(file.get("deletions").asInt()).isEqualTo(1);
        assertThat(file.get("binary").asBoolean()).isFalse();
        assertThat(file.get("diff").asText()).isEqualTo("@@ -1,2 +1,2 @@\n name: demo\n-replicas: 1\n+replicas: 2\n");
        assertThat(file.get("truncated").asBoolean()).isFalse();
    }

    @Test
    void writesNullsAndEmptyListsOut() throws Exception {
        Files.write(repo.resolve("logo.bin"), new byte[] { 1, 0, 2 });

        JsonNode answer = get("/v1/workspace/changes?repo=checkout&repo=nope");

        JsonNode binary = answer.get("repos").get(0).get("files").get(0);
        assertThat(fields(binary)).containsExactly("path", "from", "status", "additions", "deletions", "binary", "diff", "truncated");
        assertThat(binary.get("status").asText()).isEqualTo("untracked");
        assertThat(binary.get("binary").asBoolean()).isTrue();
        assertThat(binary.get("additions").isNull()).isTrue();
        assertThat(binary.get("deletions").isNull()).isTrue();
        assertThat(binary.get("diff").isNull()).isTrue();
        JsonNode nope = answer.get("repos").get(1);
        assertThat(fields(nope)).containsExactly("name", "branch", "commit", "upstream", "ahead", "files", "additions",
                "deletions", "truncated", "unpushed", "ownBranch", "problem");
        assertThat(nope.get("unpushed").asInt()).isZero();
        assertThat(nope.get("ownBranch").asBoolean()).isFalse();
        assertThat(nope.get("name").asText()).isEqualTo("nope");
        assertThat(nope.get("branch").isNull()).isTrue();
        assertThat(nope.get("commit").isNull()).isTrue();
        assertThat(nope.get("files").isArray()).isTrue();
        assertThat(nope.get("files")).isEmpty();
        assertThat(nope.get("additions").asInt()).isZero();
        assertThat(nope.get("problem").asText()).isEqualTo("There is no repository nope in the workspace folder.");
    }

    @Test
    void namesEveryStatusInSmallLetters() throws Exception {
        Files.writeString(repo.resolve("keep.txt"), "keep\n");
        Files.writeString(repo.resolve("gone.txt"), "gone\n");
        git(repo, "add", "-A");
        git(repo, "-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-q", "-m", "More");
        Files.writeString(repo.resolve("app.yaml"), "name: shop\n");
        Files.delete(repo.resolve("gone.txt"));
        git(repo, "mv", "keep.txt", "kept.txt");
        Files.writeString(repo.resolve("staged.txt"), "staged\n");
        git(repo, "add", "staged.txt");
        Files.writeString(repo.resolve("loose.txt"), "loose\n");

        JsonNode files = get("/v1/workspace/changes?repo=checkout&diffs=false").get("repos").get(0).get("files");

        List<String> said = new ArrayList<>();
        files.forEach(file -> said.add(file.get("path").asText() + " " + file.get("status").asText()));
        assertThat(said).containsExactly("app.yaml modified", "gone.txt deleted", "kept.txt renamed", "loose.txt untracked",
                "staged.txt added");
        assertThat(files.get(2).get("from").asText()).isEqualTo("keep.txt");
        files.forEach(file -> assertThat(file.get("diff").isNull()).isTrue());
    }

    @Test
    void givesTheLinesUnlessToldNotTo() throws Exception {
        Files.writeString(repo.resolve("app.yaml"), "name: demo\nreplicas: 2\n");

        assertThat(diff(get("/v1/workspace/changes?repo=checkout")).isTextual()).isTrue();
        assertThat(diff(get("/v1/workspace/changes?repo=checkout&diffs=true")).isTextual()).isTrue();
        assertThat(diff(get("/v1/workspace/changes?repo=checkout&diffs=")).isTextual()).isTrue();
        assertThat(diff(get("/v1/workspace/changes?repo=checkout&diffs=false")).isNull()).isTrue();
        assertThat(diff(get("/v1/workspace/changes?diffs=FALSE&repo=checkout")).isNull()).isTrue();
        // the counts stay either way
        assertThat(get("/v1/workspace/changes?repo=checkout&diffs=false").get("repos").get(0).get("additions").asInt()).isEqualTo(1);
    }

    @Test
    void answersInTheOrderAskedAndNeverWithAnError() throws Exception {
        JsonNode answer = get("/v1/workspace/changes?repo=nope&repo=checkout&repo={comma}&repo={dots}&repo=checkout&repo=",
                "a,b", "../checkout");

        List<String> names = new ArrayList<>();
        answer.get("repos").forEach(entry -> names.add(entry.get("name").asText()));
        // a name with a comma in it stays one name; a name asked twice is answered once; an empty one is not a name
        assertThat(names).containsExactly("nope", "checkout", "a,b", "../checkout");
        assertThat(answer.get("repos").get(1).get("problem").isNull()).isTrue();
        assertThat(answer.get("repos").get(2).get("problem").asText()).isEqualTo("There is no repository a,b in the workspace folder.");
        assertThat(answer.get("repos").get(3).get("problem").asText())
                .isEqualTo("There is no repository ../checkout in the workspace folder.");
        assertThat(answer.get("repos").get(3).get("files")).isEmpty();
    }

    @Test
    void answersAnEmptyListWhenNoRepositoryIsNamed() throws Exception {
        assertThat(body("/v1/workspace/changes")).isEqualTo("{\"repos\":[]}");
        assertThat(body("/v1/workspace/changes?diffs=false")).isEqualTo("{\"repos\":[]}");
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** @param values what stands for each {name} in the address, written so that it arrives as it is */
    private String body(String uri, Object... values) {
        return web.get().uri(uri, values).exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody(String.class).returnResult().getResponseBody();
    }

    private JsonNode get(String uri, Object... values) throws Exception {
        return json.readTree(body(uri, values));
    }

    private static JsonNode diff(JsonNode answer) {
        return answer.get("repos").get(0).get("files").get(0).get("diff");
    }

    private static List<String> fields(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static void git(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        ProcessRunner.Output output = ProcessRunner.run(command, directory, Map.of(), Duration.ofSeconds(30));
        assertThat(output.succeeded()).as("git %s: %s", String.join(" ", args), output.stderr()).isTrue();
    }

    /** A workspace that is only a folder: the changes ask for nothing else. */
    private record FolderOnly(Path directory) implements WorkspaceInboundPort {

        @Override
        public Mono<WorkspaceStatus> status() {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public RepoPlan plan(String reference) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Mono<RepoResult> use(String reference, String branch, boolean update) {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public Mono<RepoBranches> branches(String name, boolean refresh) {
            return Mono.error(new UnsupportedOperationException());
        }
    }
}
