package com.triage.agent.workspace.adapters.inbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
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
import com.triage.agent.workspace.application.WorkspacePullRequests;
import com.triage.agent.workspace.application.WorkspaceUseCase;

/**
 * The three calls a pull request is made with, as the page meets them: the address and the body
 * as a browser sends them, and the answer written the way the app writes JSON, which leaves out
 * what is null unless told otherwise. The page reads every field, so every field has to be there.
 *
 * <p>The repository looks as if it came from a firm's own GitHub; git still talks to a folder.
 */
class RestControllerWorkspacePullRequestTest {

    private static final String BRANCH = "triage/fix-pricing-url";
    private static final String IDENTITY = "\"identity\":{\"name\":\"Dana Tester\",\"email\":\"dana@example.com\"}";
    private static final String REMOTE = "\"remote\":{\"host\":\"github.example.com\",\"kind\":\"github\","
            + "\"web\":\"https://github.example.com/acme/checkout\"}";
    private static final List<String> PLAN_FIELDS = List.of("name", "branch", "base", "ownBranch", "changedFiles", "unpushed",
            "pushed", "commits", "identity", "remote", "url", "title", "description", "problem");
    private static final List<String> STEP_FIELDS = List.of("plan", "done", "problem", "output");

    @TempDir
    Path temp;

    private Path server;
    private Path repo;
    private WebTestClient web;
    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        server = Files.createDirectories(temp.resolve("server/acme/checkout"));
        git(server, "init", "-q", "-b", "main");
        Files.writeString(server.resolve("README.md"), "# checkout\n\nPricing is reached on port 8080.\n");
        Files.writeString(server.resolve("app.yaml"), "pricing: http://pricing-service:8080\n");
        git(server, "add", "-A");
        git(server, "-c", "user.name=Server", "-c", "user.email=server@example.com", "commit", "-q", "-m", "First commit");
        // what a GitHub prints when a new branch arrives
        Path hook = server.resolve(".git/hooks/post-receive");
        Files.createDirectories(hook.getParent());
        Files.writeString(hook, "#!/bin/sh\ncat >/dev/null\necho\necho \"Create a pull request for '" + BRANCH
                + "' on GitHub by visiting:\"\necho \"     https://github.example.com/acme/checkout/pull/new/" + BRANCH + "\"\necho\n");
        Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"));

        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        git(workspace, "clone", "-q", "file://" + server, "checkout");
        repo = workspace.resolve("checkout");
        git(repo, "config", "user.name", "Dana Tester");
        git(repo, "config", "user.email", "dana@example.com");
        // a login written into the address, as some people have it: it must never come back out
        String origin = "https://dana:s3cret@github.example.com/acme/checkout.git";
        git(repo, "remote", "set-url", "origin", origin);
        git(repo, "config", "url.file://" + server + ".insteadOf", origin);

        WorkspaceUseCase useCase = new WorkspaceUseCase(new ProcessGitCliAdapter(""), Clock.systemUTC(), workspace.toString(), "",
                "github.com", 900, 120);
        WorkspacePullRequests pullRequests = new WorkspacePullRequests(useCase, new ProcessGitCliAdapter(""));
        WorkspaceChanges changes = new WorkspaceChanges(useCase, new ProcessGitCliAdapter(""));
        // the same setting as spring.jackson.default-property-inclusion in application.yml
        ObjectMapper asTheAppWrites = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        web = WebTestClient.bindToController(new RestControllerWorkspaceAdapter(useCase, null, changes, pullRequests))
                .httpMessageCodecs(codecs -> codecs.defaultCodecs().jackson2JsonEncoder(new Jackson2JsonEncoder(asTheAppWrites)))
                .configureClient().responseTimeout(Duration.ofSeconds(60))
                .build();
    }

    @Test
    void answersThePlanTheCommitAndThePushWordForWord() throws Exception {
        fix();

        String plan = get("/v1/workspace/repos/checkout/pull-request");
        assertThat(plan).isEqualTo("{\"name\":\"checkout\",\"branch\":\"main\",\"base\":\"main\",\"ownBranch\":false,"
                + "\"changedFiles\":2,\"unpushed\":0,\"pushed\":false,\"commits\":[]," + IDENTITY + "," + REMOTE
                + ",\"url\":null,\"title\":null,\"description\":null,\"problem\":null}");

        String commit = post("/v1/workspace/repos/checkout/commit", "{\"branch\":\"" + BRANCH
                + "\",\"message\":\"Point checkout at port 8081\\n\\nPricing moved.\",\"files\":[\"README.md\"]}");
        String id = out(repo, "rev-parse", "--short", "HEAD").strip();
        assertThat(commit).isEqualTo("{\"plan\":{\"name\":\"checkout\",\"branch\":\"" + BRANCH + "\",\"base\":\"main\","
                + "\"ownBranch\":true,\"changedFiles\":1,\"unpushed\":1,\"pushed\":false,\"commits\":[{\"id\":\"" + id
                + "\",\"subject\":\"Point checkout at port 8081\"}]," + IDENTITY + "," + REMOTE
                + ",\"url\":null,\"title\":\"Point checkout at port 8081\",\"description\":\"Pricing moved.\",\"problem\":null},"
                + "\"done\":true,\"problem\":null,\"output\":null}");

        String push = post("/v1/workspace/repos/checkout/push", "{}");
        assertThat(push).isEqualTo("{\"plan\":{\"name\":\"checkout\",\"branch\":\"" + BRANCH + "\",\"base\":\"main\","
                + "\"ownBranch\":true,\"changedFiles\":1,\"unpushed\":0,\"pushed\":true,\"commits\":[]," + IDENTITY + "," + REMOTE
                + ",\"url\":\"https://github.example.com/acme/checkout/compare/main..." + BRANCH
                + "?expand=1&title=Point%20checkout%20at%20port%208081&body=Pricing%20moved.\","
                + "\"title\":\"Point checkout at port 8081\",\"description\":\"Pricing moved.\",\"problem\":null},"
                + "\"done\":true,\"problem\":null,\"output\":null}");
        assertThat(out(server, "rev-parse", "refs/heads/" + BRANCH).strip()).startsWith(id);
        // the login in the address of origin never came out, in none of the three
        assertThat(plan + commit + push).doesNotContain("s3cret").doesNotContain("dana:").doesNotContain("@github");
        // and the plan asked for again says what the push said
        assertThat(get("/v1/workspace/repos/checkout/pull-request")).isEqualTo(push.substring("{\"plan\":".length(),
                push.indexOf(",\"done\":")));
    }

    @Test
    void writesEveryFieldOfAPlanAlsoWhenThereIsNothingToSay() throws Exception {
        JsonNode plan = json.readTree(get("/v1/workspace/repos/checkout/pull-request"));

        assertThat(fields(plan)).containsExactlyElementsOf(PLAN_FIELDS);
        assertThat(fields(plan.get("identity"))).containsExactly("name", "email");
        assertThat(fields(plan.get("remote"))).containsExactly("host", "kind", "web");
        assertThat(plan.get("ownBranch").isBoolean()).isTrue();
        assertThat(plan.get("pushed").isBoolean()).isTrue();
        assertThat(plan.get("changedFiles").isInt()).isTrue();
        assertThat(plan.get("unpushed").isInt()).isTrue();
        assertThat(plan.get("commits").isArray()).isTrue();
        assertThat(plan.get("url").isNull()).isTrue();
        assertThat(plan.get("title").isNull()).isTrue();
        assertThat(plan.get("description").isNull()).isTrue();
        assertThat(plan.get("problem").isNull()).isTrue();

        // a repository that is not there: the same fields, the nested ones too
        JsonNode nope = json.readTree(get("/v1/workspace/repos/nope/pull-request"));
        assertThat(fields(nope)).containsExactlyElementsOf(PLAN_FIELDS);
        assertThat(nope.get("name").asText()).isEqualTo("nope");
        assertThat(nope.get("branch").isNull()).isTrue();
        assertThat(nope.get("base").isNull()).isTrue();
        assertThat(nope.get("commits")).isEmpty();
        assertThat(fields(nope.get("identity"))).containsExactly("name", "email");
        assertThat(nope.get("identity").get("name").isNull()).isTrue();
        assertThat(fields(nope.get("remote"))).containsExactly("host", "kind", "web");
        assertThat(nope.get("remote").get("host").isNull()).isTrue();
        assertThat(nope.get("remote").get("kind").asText()).isEqualTo("unknown");
        assertThat(nope.get("problem").asText()).isEqualTo("There is no repository nope in the workspace folder.");
    }

    @Test
    void aNameThatPointsOutOfTheWorkspaceIsAnsweredInWordsAndTouchesNothing() throws Exception {
        // a repository right above the workspace, which ".." would reach
        git(temp, "init", "-q", "-b", "main");
        Files.writeString(temp.resolve("outside.txt"), "outside\n");
        fix();

        for (String name : List.of("../..", "..", "checkout/.git", "checkout/..", "nope", "a b", "%2e%2e")) {
            JsonNode plan = json.readTree(get("/v1/workspace/repos/{name}/pull-request", name));
            JsonNode commit = json.readTree(post("/v1/workspace/repos/{name}/commit",
                    "{\"branch\":\"" + BRANCH + "\",\"message\":\"x\",\"files\":[\"outside.txt\"]}", name));
            JsonNode push = json.readTree(post("/v1/workspace/repos/{name}/push", "{}", name));

            String sentence = "There is no repository " + name + " in the workspace folder.";
            assertThat(fields(plan)).as(name).containsExactlyElementsOf(PLAN_FIELDS);
            assertThat(plan.get("problem").asText()).isEqualTo(sentence);
            assertThat(fields(commit)).containsExactlyElementsOf(STEP_FIELDS);
            assertThat(commit.get("done").asBoolean()).isFalse();
            assertThat(commit.get("problem").asText()).isEqualTo(sentence);
            assertThat(commit.get("output").isNull()).isTrue();
            assertThat(fields(commit.get("plan"))).containsExactlyElementsOf(PLAN_FIELDS);
            assertThat(push.get("done").asBoolean()).isFalse();
            assertThat(push.get("problem").asText()).isEqualTo(sentence);
        }
        assertThat(out(temp, "status", "--porcelain")).contains("?? outside.txt");
        assertThat(out(temp, "branch", "--list")).doesNotContain("triage");
        assertThat(out(repo, "branch", "--show-current").strip()).isEqualTo("main");
        assertThat(out(server, "branch", "--list").strip()).isEqualTo("* main");
    }

    @Test
    void aCommitThatIsRefusedIsAnsweredWithASentenceNotWithAnError() throws Exception {
        fix();

        // nothing in the body, no body at all, a name that cannot be a branch, a path that leads out
        Map<String, String> refused = Map.of(
                "{}", "Give the new branch a name first.",
                "", "Give the new branch a name first.",
                "{\"branch\":\"main\",\"message\":\"x\",\"files\":[\"README.md\"]}",
                "main is the branch the work started from. A pull request needs a branch of its own, so give the new branch another name.",
                "{\"branch\":\"a..b\",\"message\":\"x\",\"files\":[\"README.md\"]}",
                "\"a..b\" cannot be the name of a branch. Use letters, digits, dashes and slashes, for example triage/fix-pricing-url.",
                "{\"branch\":\"" + BRANCH + "\",\"message\":\"x\",\"files\":[\"../outside.txt\"]}",
                "../outside.txt is not a path inside the repository.",
                "{\"branch\":\"" + BRANCH + "\",\"message\":\"x\",\"files\":[\".git/config\"]}",
                ".git/config is inside git's own folder, which is never committed.",
                "{\"branch\":\"" + BRANCH + "\",\"message\":\" \",\"files\":[\"README.md\"]}",
                "Write a message for the commit first.",
                "{\"branch\":\"" + BRANCH + "\",\"message\":\"x\"}",
                "Choose at least one file to commit.",
                "{\"branch\":\"" + BRANCH + "\",\"message\":\"x\",\"files\":[null],\"more\":true}",
                "One of the files to commit has no path.");
        for (Map.Entry<String, String> entry : refused.entrySet()) {
            JsonNode answer = json.readTree(post("/v1/workspace/repos/checkout/commit", entry.getKey()));

            assertThat(fields(answer)).as(entry.getKey()).containsExactlyElementsOf(STEP_FIELDS);
            assertThat(answer.get("done").asBoolean()).isFalse();
            assertThat(answer.get("problem").asText()).isEqualTo(entry.getValue());
            assertThat(answer.get("output").isNull()).isTrue();
            assertThat(answer.get("plan").get("branch").asText()).isEqualTo("main");
            assertThat(answer.get("plan").get("changedFiles").asInt()).isEqualTo(2);
        }
        // a push of the branch the work started from is refused the same way, body or none
        for (String body : List.of("{}", "")) {
            JsonNode push = json.readTree(post("/v1/workspace/repos/checkout/push", body));
            assertThat(fields(push)).containsExactlyElementsOf(STEP_FIELDS);
            assertThat(push.get("done").asBoolean()).isFalse();
            assertThat(push.get("problem").asText()).isEqualTo("checkout is on main, which was not made here for a pull request,"
                    + " so it is not pushed from here. Commit the changes to a new branch first.");
        }
        assertThat(out(repo, "branch", "--list").strip()).isEqualTo("* main");
        assertThat(out(server, "branch", "--list").strip()).isEqualTo("* main");
    }

    @Test
    void aCheckThatRefusesTheCommitComesBackAsASentenceWithGitsLinesBesideIt() throws Exception {
        fix();
        Path hook = repo.resolve(".git/hooks/pre-commit");
        Files.createDirectories(hook.getParent());
        Files.writeString(hook, "#!/bin/sh\necho 'lint: line too long in README.md' >&2\nexit 1\n");
        Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"));

        JsonNode answer = json.readTree(post("/v1/workspace/repos/checkout/commit",
                "{\"branch\":\"" + BRANCH + "\",\"message\":\"Fix the port\",\"files\":[\"README.md\"]}"));

        assertThat(answer.get("done").asBoolean()).isFalse();
        assertThat(answer.get("problem").asText()).isEqualTo("git did not make the commit. A check of the repository's own may"
                + " have refused it. What git said is below. Your changes are still there, now on the new branch " + BRANCH + ".");
        assertThat(answer.get("output").asText()).isEqualTo("lint: line too long in README.md");
        assertThat(answer.get("plan").get("branch").asText()).isEqualTo(BRANCH);
        assertThat(answer.get("plan").get("ownBranch").asBoolean()).isTrue();
    }

    @Test
    void theChangesSayWhatThePullRequestButtonReads() throws Exception {
        fix();
        assertThat(changesOfCheckout().get("ownBranch").asBoolean()).isFalse();
        assertThat(changesOfCheckout().get("unpushed").asInt()).isZero();

        post("/v1/workspace/repos/checkout/commit", "{\"branch\":\"" + BRANCH + "\",\"message\":\"Fix the port\",\"files\":[\"README.md\"]}");
        assertThat(changesOfCheckout().get("ownBranch").asBoolean()).isTrue();
        assertThat(changesOfCheckout().get("unpushed").asInt()).isEqualTo(1);
        assertThat(changesOfCheckout().get("files")).hasSize(1);

        post("/v1/workspace/repos/checkout/push", "{}");
        assertThat(changesOfCheckout().get("ownBranch").asBoolean()).isTrue();
        assertThat(changesOfCheckout().get("unpushed").asInt()).isZero();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** What an agent would do: point checkout at the new port, in two files. */
    private void fix() throws Exception {
        Files.writeString(repo.resolve("README.md"), "# checkout\n\nPricing is reached on port 8081.\n");
        Files.writeString(repo.resolve("app.yaml"), "pricing: http://pricing-service:8081\n");
    }

    private JsonNode changesOfCheckout() throws Exception {
        return json.readTree(get("/v1/workspace/changes?repo=checkout&diffs=false")).get("repos").get(0);
    }

    /** @param values what stands for each {name} in the address, written so that it arrives as it is */
    private String get(String uri, Object... values) {
        return web.get().uri(uri, values).exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody(String.class).returnResult().getResponseBody();
    }

    /** @param body the JSON to send; empty for a call with no body at all */
    private String post(String uri, String body, Object... values) {
        WebTestClient.RequestBodySpec call = web.post().uri(uri, values);
        WebTestClient.RequestHeadersSpec<?> sent = body.isEmpty() ? call
                : call.contentType(MediaType.APPLICATION_JSON).bodyValue(body);
        return sent.exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody(String.class).returnResult().getResponseBody();
    }

    private static List<String> fields(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static String out(Path directory, String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(args));
        ProcessRunner.Output output = ProcessRunner.run(command, directory, Map.of(), Duration.ofSeconds(30));
        assertThat(output.succeeded()).as("git %s: %s", String.join(" ", args), output.stderr()).isTrue();
        return output.stdout();
    }

    private static void git(Path directory, String... args) throws Exception {
        out(directory, args);
    }
}
