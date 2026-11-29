package com.triage.agent.devin.adapters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.devin.adapters.outbound.DevinHttpAdapter;
import com.triage.agent.devin.adapters.outbound.DevinHttpAdapterAccess;
import com.triage.agent.devin.adapters.outbound.DevinTokenProvider;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.Attachment;
import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinSession;
import com.triage.agent.devin.domain.MessagePage;
import com.triage.agent.devin.domain.NewSession;

import io.netty.handler.codec.http.HttpResponseStatus;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/** Runs the adapter against a small stand-in HTTP server that behaves like Devin and an OAuth endpoint. */
class DevinHttpAdapterTest {

    record Seen(String method, String uri, String authorization, String contentType, String body) {
    }

    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final AtomicInteger tokensIssued = new AtomicInteger();
    private final AtomicInteger failNextSessions = new AtomicInteger();
    private final AtomicInteger rejectNextWith401 = new AtomicInteger();
    private volatile boolean listNotRouted;
    /** How the last call said how long its body is. */
    private volatile String lastLength;
    private volatile String lastTransferEncoding;
    private DisposableServer server;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void start() {
        server = HttpServer.create().host("127.0.0.1").port(0).route(routes -> routes
                .post("/oauth2/token", (request, response) -> request.receive().aggregate().asString()
                        .defaultIfEmpty("").flatMap(body -> {
                            seen.add(new Seen("POST", request.uri(), null, request.requestHeaders().get("Content-Type"),
                                    body));
                            int n = tokensIssued.incrementAndGet();
                            return response.header("Content-Type", "application/json")
                                    .sendString(Mono.just("{\"access_token\":\"tok-" + n + "\",\"expires_in\":3600}"))
                                    .then();
                        }))
                .route(request -> request.uri().startsWith("/devin/api/v3/"), (request, response) -> request.receive()
                        .aggregate().asString(StandardCharsets.ISO_8859_1).defaultIfEmpty("").flatMap(body -> {
                            String auth = request.requestHeaders().get("Authorization");
                            lastLength = request.requestHeaders().get("Content-Length");
                            lastTransferEncoding = request.requestHeaders().get("Transfer-Encoding");
                            seen.add(new Seen(request.method().name(), request.uri(), auth,
                                    request.requestHeaders().get("Content-Type"), body));
                            if (rejectNextWith401.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                                return response.status(HttpResponseStatus.UNAUTHORIZED)
                                        .sendString(Mono.just("{\"detail\":\"token expired\"}")).then();
                            }
                            String uri = request.uri();
                            String json;
                            if (uri.contains("/attachments")) {
                                json = "{\"attachment_id\":\"att-1\",\"name\":\"triage-evidence.zip\","
                                        + "\"url\":\"https://files.example/att-1\"}";
                            } else if (uri.contains("/messages") && request.method().name().equals("POST")) {
                                json = session();
                            } else if (listNotRouted && (uri.contains("/sessions?") || uri.contains("connection-check"))) {
                                return response.status(HttpResponseStatus.NOT_FOUND)
                                        .sendString(Mono.just("{\"message\":\"no Route matched with those values\"}"))
                                        .then();
                            } else if (uri.contains("/messages")) {
                                json = "{\"items\":[{\"event_id\":\"e1\",\"source\":\"devin\",\"message\":\"Looking"
                                        + " at logs\\nmore\",\"created_at\":1700000000}],\"has_next_page\":false,"
                                        + "\"end_cursor\":null}";
                            } else if (uri.contains("/sessions/devin-1")) {
                                if (failNextSessions.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                                    return response.status(HttpResponseStatus.SERVICE_UNAVAILABLE)
                                            .sendString(Mono.just("busy")).then();
                                }
                                json = session();
                            } else if (uri.endsWith("/sessions") && request.method().name().equals("POST")) {
                                if (failNextSessions.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                                    return response.status(HttpResponseStatus.SERVICE_UNAVAILABLE)
                                            .sendString(Mono.just("busy")).then();
                                }
                                json = session();
                            } else {
                                json = "{}";
                            }
                            return response.header("Content-Type", "application/json").sendString(Mono.just(json))
                                    .then();
                        })))
                .bindNow();
    }

    private static String session() {
        return "{\"session_id\":\"devin-1\",\"url\":\"https://app.devin.example/sessions/1\",\"status\":\"running\","
                + "\"status_detail\":\"working\",\"tags\":[],\"acus_consumed\":1.5,\"created_at\":1,\"updated_at\":2,"
                + "\"org_id\":\"org-1\",\"pull_requests\":[{\"pr_url\":\"https://github.example/o/r/pull/7\","
                + "\"pr_state\":\"open\"}],\"structured_output\":{\"summary\":\"bad env var\",\"confidence\":80}}";
    }

    @AfterEach
    void stop() {
        server.disposeNow();
    }

    private DevinHttpAdapter adapter(boolean oauth) {
        String base = "http://127.0.0.1:" + server.port();
        DevinProperties properties = new DevinProperties(base + "/devin/api/", "  org-1 ", oauth ? null : "static-token",
                oauth ? new DevinProperties.OAuth(base + "/oauth2/token", "client", "secret", "devin.read") : null,
                Duration.ofSeconds(5), null, null, null, null, 0, null, null, null, null);
        WebClient.Builder builder = WebClient.builder();
        DevinTokenProvider tokens = new DevinTokenProvider(properties, builder, Clock.systemUTC());
        return DevinHttpAdapterAccess.create(properties, tokens, mapper, builder, Duration.ofMillis(10));
    }

    @Test
    void createsSessionsUnderTheOrganizationPathWithTheFieldsDevinExpects() throws Exception {
        DevinSession session = adapter(false).createSession(new NewSession("fix it", List.of("acme/checkout"),
                "Triage: crash", List.of("triage-agent"), 10, "playbook-1", List.of("https://files.example/att-1"),
                Map.of("type", "object"), "fast")).block();

        Seen call = seen.get(0);
        assertThat(call.uri()).isEqualTo("/devin/api/v3/organizations/org-1/sessions");
        assertThat(call.authorization()).isEqualTo("Bearer static-token");
        var body = mapper.readTree(call.body());
        assertThat(body.path("prompt").asText()).isEqualTo("fix it");
        assertThat(body.path("repos").get(0).asText()).isEqualTo("acme/checkout");
        assertThat(body.path("playbook_id").asText()).isEqualTo("playbook-1");
        assertThat(body.path("attachment_urls").get(0).asText()).isEqualTo("https://files.example/att-1");
        assertThat(body.path("max_acu_limit").asInt()).isEqualTo(10);
        assertThat(body.has("structured_output_schema")).isTrue();
        assertThat(body.path("devin_mode").asText()).isEqualTo("fast");

        assertThat(session.sessionId()).isEqualTo("devin-1");
        assertThat(session.status()).isEqualTo("running");
        assertThat(session.statusDetail()).isEqualTo("working");
        assertThat(session.acusConsumed()).isEqualTo(1.5);
        // Devin's own clock for the session: a change in it says the session moved
        assertThat(session.updatedAt()).isEqualTo(2);
        assertThat(session.pullRequests()).extracting(DevinSession.PullRequest::url)
                .containsExactly("https://github.example/o/r/pull/7");
        assertThat(session.structuredOutput().path("confidence").asInt()).isEqualTo(80);
    }

    @Test
    void getsAnOAuthTokenOnceAndReusesIt() {
        DevinHttpAdapter devin = adapter(true);

        devin.getSession("devin-1").block();
        devin.getSession("devin-1").block();

        assertThat(tokensIssued).hasValue(1);
        Seen tokenCall = seen.get(0);
        assertThat(tokenCall.contentType()).startsWith("application/x-www-form-urlencoded");
        assertThat(tokenCall.body()).contains("grant_type=client_credentials").contains("client_id=client")
                .contains("client_secret=secret").contains("scope=devin.read");
        assertThat(seen.stream().filter(s -> s.uri().contains("/sessions/")).map(Seen::authorization))
                .containsOnly("Bearer tok-1");
    }

    @Test
    void onA401GetsANewTokenAndTriesOnceMore() {
        DevinHttpAdapter devin = adapter(true);
        devin.getSession("devin-1").block();
        rejectNextWith401.set(1);

        DevinSession session = devin.getSession("devin-1").block();

        assertThat(session.sessionId()).isEqualTo("devin-1");
        assertThat(tokensIssued).hasValue(2);
        assertThat(seen.get(seen.size() - 1).authorization()).isEqualTo("Bearer tok-2");
    }

    @Test
    void aSecond401IsReportedNotRetriedForever() {
        DevinHttpAdapter devin = adapter(true);
        rejectNextWith401.set(5);

        assertThatThrownBy(() -> devin.getSession("devin-1").block())
                .isInstanceOfSatisfying(DevinApiException.class, error -> {
                    assertThat(error.status()).isEqualTo(401);
                    assertThat(error.getMessage()).isEqualTo("token expired");
                });
        assertThat(tokensIssued).hasValue(2);
    }

    @Test
    void retriesReadsOnServerErrorsButNeverRetriesCreatingASession() {
        DevinHttpAdapter devin = adapter(false);
        failNextSessions.set(2);
        assertThat(devin.getSession("devin-1").block().sessionId()).isEqualTo("devin-1");

        failNextSessions.set(1);
        assertThatThrownBy(() -> devin.createSession(new NewSession("p", null, null, null, null, null, null, null, null))
                .block()).isInstanceOfSatisfying(DevinApiException.class,
                        error -> assertThat(error.status()).isEqualTo(503));
        assertThat(seen.stream().filter(s -> s.method().equals("POST"))).hasSize(1);
    }

    @Test
    void uploadsFilesAsMultipartUnderTheFieldFile() {
        Attachment attachment = adapter(false).upload("triage-evidence.zip", "application/zip",
                "PK-zip-bytes".getBytes(StandardCharsets.UTF_8)).block();

        Seen call = seen.get(0);
        assertThat(call.uri()).isEqualTo("/devin/api/v3/organizations/org-1/attachments");
        assertThat(call.contentType()).startsWith("multipart/form-data");
        assertThat(call.body()).contains("name=\"file\"").contains("filename=\"triage-evidence.zip\"")
                .contains("Content-Type: application/zip").contains("PK-zip-bytes");
        assertThat(attachment.url()).isEqualTo("https://files.example/att-1");
    }

    /**
     * A gateway has to know how long a body is before it lets it through, and many refuse one sent
     * in chunks of unknown total length, whatever its size. So an upload says its length up front.
     */
    @Test
    void anUploadSaysItsLengthUpFrontInsteadOfGoingInChunks() {
        byte[] file = new byte[300_000];
        new java.util.Random(7).nextBytes(file);

        adapter(false).upload("screenshot-1.png", "image/png", file).block();

        Seen call = seen.get(0);
        assertThat(lastTransferEncoding).as("no chunked transfer").isNull();
        assertThat(lastLength).as("the length of the whole request body").isNotNull();
        assertThat(Long.parseLong(lastLength)).isEqualTo(call.body().length()).isGreaterThan(file.length);
        // the file arrives byte for byte between the part's headers and the closing boundary
        String boundary = call.contentType().substring(call.contentType().indexOf("boundary=") + 9);
        String body = call.body();
        int start = body.indexOf("\r\n\r\n") + 4;
        int end = body.lastIndexOf("\r\n--" + boundary + "--");
        assertThat(body.substring(start, end).getBytes(StandardCharsets.ISO_8859_1)).isEqualTo(file);
        assertThat(body).startsWith("--" + boundary + "\r\n").endsWith("--" + boundary + "--\r\n");
    }

    @Test
    void aFileNameCannotBreakOutOfItsHeader() {
        adapter(false).upload("a\"b\r\nX-Evil: 1.png", "image/png", new byte[] {1, 2, 3}).block();

        assertThat(seen.get(0).body()).contains("filename=\"a_b__X-Evil: 1.png\"").doesNotContain("\r\nX-Evil");
    }

    @Test
    void readsMessages() {
        MessagePage page = adapter(false).messages("devin-1", null).block();

        assertThat(seen.get(0).uri()).isEqualTo("/devin/api/v3/organizations/org-1/sessions/devin-1/messages?first=200");
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().get(0).fromDevin()).isTrue();
        assertThat(page.hasNextPage()).isFalse();
        assertThat(page.endCursor()).isNull();
    }

    @Test
    void readsMessagesAfterACursor() {
        adapter(false).messages("devin-1", "cursor 1").block();

        assertThat(seen.get(0).uri()).contains("/sessions/devin-1/messages?first=200&after=cursor%201");
    }

    @Test
    void sendsAMessageWithFilesOnlyWhenThereAreFiles() throws Exception {
        DevinHttpAdapter devin = adapter(false);

        devin.sendMessage("devin-1", "here you go", List.of("https://files.example/more.zip")).block();
        devin.sendMessage("devin-1", "and this", null).block();

        assertThat(seen.get(0).method()).isEqualTo("POST");
        assertThat(seen.get(0).uri()).isEqualTo("/devin/api/v3/organizations/org-1/sessions/devin-1/messages");
        var first = mapper.readTree(seen.get(0).body());
        assertThat(first.path("message").asText()).isEqualTo("here you go");
        assertThat(first.path("attachment_urls").get(0).asText()).isEqualTo("https://files.example/more.zip");
        assertThat(mapper.readTree(seen.get(1).body()).has("attachment_urls")).isFalse();
    }

    @Test
    void theConnectionCheckWorksThroughAGatewayThatDoesNotRouteListingSessions() {
        assertThat(adapter(false).check().block()).isEqualTo("An authenticated call worked.");

        listNotRouted = true;
        assertThat(adapter(false).check().block()).contains("does not allow listing sessions");

        // a wrong token is still a failure, whatever is routed
        rejectNextWith401.set(5);
        assertThatThrownBy(() -> adapter(false).check().block()).isInstanceOfSatisfying(DevinApiException.class,
                error -> assertThat(error.status()).isEqualTo(401));
    }

    @Test
    void neverPrintsSecrets() {
        DevinProperties properties = new DevinProperties("https://devin.example", "org-1", "static-token-value",
                new DevinProperties.OAuth("https://login.example/token", "client", "client-secret-value", null),
                null, null, null, null, null, 0, null, null, null, null);

        assertThat(properties.toString()).doesNotContain("static-token-value", "client-secret-value")
                .contains("org-1");
        assertThat(properties.oauth().toString()).doesNotContain("client-secret-value");
    }

    @Test
    void explainsACertificateProblemInWordsTheUserCanActOn() {
        Throwable pkix = new javax.net.ssl.SSLHandshakeException("PKIX path building failed: unable to find valid "
                + "certification path to requested target");

        assertThat(DevinHttpAdapter.connectionProblem(pkix)).contains("triage.devin.ca-file");
        assertThat(DevinHttpAdapter.connectionProblem(new java.net.UnknownHostException("devin.example.test")))
                .contains("devin.example.test");
    }

    @Test
    void refusesIdsThatCouldChangeThePath() {
        assertThatThrownBy(() -> adapter(false).getSession("../../admin").block())
                .isInstanceOf(DevinApiException.class);
        assertThat(seen).isEmpty();
    }

    @Test
    void saysWhatIsMissingWhenNotConfigured() {
        DevinProperties empty = new DevinProperties(null, null, null, null, null, null, null, null, null, 0, null, null, null,
                null);
        DevinHttpAdapter devin = DevinHttpAdapterAccess.create(empty,
                new DevinTokenProvider(empty, WebClient.builder(), Clock.systemUTC()), mapper, WebClient.builder(),
                Duration.ofMillis(10));

        assertThatThrownBy(() -> devin.check().block()).hasMessageContaining("triage.devin.base-url");
    }
}
