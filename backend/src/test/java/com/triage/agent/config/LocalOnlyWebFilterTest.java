package com.triage.agent.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.publisher.Mono;

class LocalOnlyWebFilterTest {

    @TempDir
    Path home;

    private BridgeToken token;
    private LocalOnlyWebFilter filter;
    private String secret;

    @BeforeEach
    void setUp() throws Exception {
        token = new BridgeToken(home.toString());
        filter = new LocalOnlyWebFilter(token);
        secret = Files.readString(token.file()).trim();
    }

    @Test
    void createsAPrivateTokenAndReusesItOnRestart() throws Exception {
        assertThat(secret).hasSizeGreaterThanOrEqualTo(32);
        assertThat(token.matches(secret)).isTrue();
        assertThat(token.matches(secret + "x")).isFalse();
        assertThat(token.matches(null)).isFalse();

        BridgeToken restarted = new BridgeToken(home.toString());
        assertThat(restarted.matches(secret)).isTrue();
    }

    @Test
    void allowsLoopbackRequestsFromTheUi() {
        assertThat(status(MockServerHttpRequest.get("/v1/bridge/status").header(HttpHeaders.HOST, "localhost:8790")))
                .isNull();
        assertThat(status(MockServerHttpRequest.post("/v1/prompts").header(HttpHeaders.HOST, "127.0.0.1:8790")
                .header(HttpHeaders.ORIGIN, "http://localhost:3000"))).isNull();
        assertThat(status(MockServerHttpRequest.get("/ws/prompts/abc").header(HttpHeaders.HOST, "[::1]:8790")
                .header(HttpHeaders.ORIGIN, "http://[::1]:8790"))).isNull();
    }

    @Test
    void blocksOtherHostsAndOrigins() {
        // DNS rebinding: the browser thinks it is talking to evil.example
        assertThat(status(MockServerHttpRequest.get("/v1/bridge/status").header(HttpHeaders.HOST, "evil.example:8790")))
                .isEqualTo(HttpStatus.FORBIDDEN);
        // another web site calling the API or opening a prompt socket
        assertThat(status(MockServerHttpRequest.post("/v1/prompts").header(HttpHeaders.HOST, "localhost:8790")
                .header(HttpHeaders.ORIGIN, "https://evil.example"))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(status(MockServerHttpRequest.get("/ws/prompts/abc").header(HttpHeaders.HOST, "localhost:8790")
                .header(HttpHeaders.ORIGIN, "https://localhost.evil.example"))).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void bridgeEndpointNeedsThePairingTokenAndNoBrowser() {
        MockServerHttpRequest.BaseBuilder<?> noToken = MockServerHttpRequest.get("/ws/bridge")
                .header(HttpHeaders.HOST, "127.0.0.1:8790");
        assertThat(status(noToken)).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(status(MockServerHttpRequest.get("/ws/bridge").header(HttpHeaders.HOST, "127.0.0.1:8790")
                .header(HttpHeaders.AUTHORIZATION, "Bearer wrong"))).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(status(MockServerHttpRequest.get("/ws/bridge").header(HttpHeaders.HOST, "127.0.0.1:8790")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + secret))).isNull();

        // even with the token, a browser page (which always sends Origin) may not act as the bridge
        assertThat(status(MockServerHttpRequest.get("/ws/bridge").header(HttpHeaders.HOST, "127.0.0.1:8790")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + secret)
                .header(HttpHeaders.ORIGIN, "http://localhost:3000"))).isEqualTo(HttpStatus.FORBIDDEN);
    }

    /** @return the rejection status, or null when the request was passed down the chain */
    private HttpStatusCode status(MockServerHttpRequest.BaseBuilder<?> request) {
        MockServerWebExchange exchange = MockServerWebExchange.from(request.build());
        AtomicBoolean passed = new AtomicBoolean();
        filter.filter(exchange, e -> {
            passed.set(true);
            return Mono.empty();
        }).block();
        assertThat(passed.get()).isEqualTo(exchange.getResponse().getStatusCode() == null);
        return exchange.getResponse().getStatusCode();
    }
}
