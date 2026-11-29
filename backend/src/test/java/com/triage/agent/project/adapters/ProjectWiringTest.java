package com.triage.agent.project.adapters;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/** The whole app starts with the project slice in it, and its API answers as the page expects. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "triage.oc.path=/nonexistent/oc" })
class ProjectWiringTest {

    @TempDir
    static Path home;

    @DynamicPropertySource
    static void home(DynamicPropertyRegistry registry) {
        registry.add("triage.home", () -> home.toString());
        registry.add("triage.devin.token", () -> "");
    }

    @Autowired
    WebTestClient web;

    @Test
    void aProjectIsMadeListedChangedAndRemoved() throws Exception {
        String place = home.resolve("projects").toString();
        web.get().uri("/v1/projects").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.projects").isArray().jsonPath("$.projects.length()").isEqualTo(0)
                .jsonPath("$.place").isEqualTo(place);

        String draft = """
                {"name": " Checkout ", "repos": [{"name": "checkout", "origin": "https://me:s3cret@github.com/acme/checkout.git",
                 "branch": "main"}, {"name": "pricing"}], "clusters": [{"context": "kind-local", "name": "Local"}],
                 "skills": [], "agent": "copilot"}""";
        Map<?, ?> made = web.post().uri("/v1/projects").contentType(MediaType.APPLICATION_JSON).bodyValue(draft).exchange()
                .expectStatus().isCreated().expectBody(Map.class).returnResult().getResponseBody();
        String id = (String) made.get("id");

        assertThat(made.get("name")).isEqualTo("Checkout");
        assertThat(made.get("repos")).isEqualTo(java.util.List.of(
                Map.of("name", "checkout", "origin", "https://github.com/acme/checkout.git", "branch", "main"),
                Map.of("name", "pricing")));
        assertThat(made.get("clusters")).isEqualTo(java.util.List.of(Map.of("context", "kind-local", "name", "Local")));
        assertThat(made.get("skills")).isEqualTo(java.util.List.of());
        assertThat((String) made.get("createdAt")).matches("\\d{4}-\\d\\d-\\d\\dT.*Z").isEqualTo(made.get("updatedAt"));
        assertThat(Files.readString(home.resolve("projects").resolve(id + ".json"))).doesNotContain("s3cret");

        web.post().uri("/v1/projects").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\": \"CHECKOUT\", \"repos\": [{\"name\": \"x\"}]}").exchange()
                .expectStatus().isEqualTo(409).expectBody().jsonPath("$.error")
                .isEqualTo("A project called CHECKOUT already exists. Pick another name, or update that one.");
        web.post().uri("/v1/projects").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\": \"Nothing\", \"repos\": [], \"clusters\": []}").exchange()
                .expectStatus().isBadRequest().expectBody().jsonPath("$.error")
                .isEqualTo("Pick at least one repository or cluster for the project.");

        web.put().uri("/v1/projects/" + id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\": \"Checkout\", \"repos\": [{\"name\": \"checkout\"}]}").exchange()
                .expectStatus().isOk().expectBody()
                .jsonPath("$.id").isEqualTo(id).jsonPath("$.createdAt").isEqualTo(made.get("createdAt"))
                .jsonPath("$.clusters.length()").isEqualTo(0).jsonPath("$.skills.length()").isEqualTo(0)
                .jsonPath("$.agent").doesNotExist().jsonPath("$.repos[0].origin").doesNotExist();
        web.get().uri("/v1/projects").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.projects.length()").isEqualTo(1).jsonPath("$.projects[0].id").isEqualTo(id);

        web.delete().uri("/v1/projects/" + id).exchange().expectStatus().isNoContent();
        web.delete().uri("/v1/projects/" + id).exchange().expectStatus().isNotFound().expectBody()
                .jsonPath("$.error").value(error -> assertThat((String) error).startsWith("There is no such project"));
        web.put().uri("/v1/projects/" + id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"name\": \"Checkout\", \"repos\": [{\"name\": \"checkout\"}]}").exchange()
                .expectStatus().isNotFound();
        web.delete().uri("/v1/projects/..%2F..%2Fsecrets").exchange().expectStatus().isNotFound();
    }
}
