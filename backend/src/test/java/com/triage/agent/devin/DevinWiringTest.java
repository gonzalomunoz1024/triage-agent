package com.triage.agent.devin;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

import com.triage.agent.devin.domain.DevinStatus;

/** The whole app starts with the Devin slice in it, and its API answers on loopback. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "triage.oc.path=/nonexistent/oc" })
class DevinWiringTest {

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
    void reportsWhatIsMissingBeforeDevinIsSetUp() {
        DevinStatus status = web.get().uri("/v1/devin/status").exchange().expectStatus().isOk()
                .expectBody(DevinStatus.class).returnResult().getResponseBody();

        assertThat(status.configured()).isFalse();
        assertThat(status.problem()).contains("base-url");
        web.get().uri("/v1/devin/triages").exchange().expectStatus().isOk().expectBody().json("[]");
        web.get().uri("/v1/devin/triages/dt-nope").exchange().expectStatus().isNotFound();
    }
}
