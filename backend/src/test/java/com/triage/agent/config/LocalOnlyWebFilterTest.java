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

    @Test
    void bridgeEndpointAcceptsAProofInsteadOfTheToken() throws Exception {
        String nonce = "ab".repeat(32);
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        String proof = java.util.HexFormat.of().formatHex(
                mac.doFinal(("triage-bridge client v2|" + nonce).getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        assertThat(status(bridgeRequest(nonce, proof))).isNull();
        assertThat(status(bridgeRequest(nonce, proof.replace(proof.charAt(0), proof.charAt(0) == 'a' ? 'b' : 'a'))))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(bridgeRequest(nonce, "not-hex"))).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(bridgeRequest(nonce, null))).isEqualTo(HttpStatus.UNAUTHORIZED);
        // a proof is for one nonce only
        assertThat(status(bridgeRequest("cd".repeat(32), proof))).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(bridgeRequest("short", proof))).isEqualTo(HttpStatus.UNAUTHORIZED);
        // a nonce header switches the token path off, so the token cannot be smuggled next to a bad proof
        assertThat(status(bridgeRequest(nonce, "00").header(HttpHeaders.AUTHORIZATION, "Bearer " + secret)))
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void theAppProvesItselfAndBothSidesDeriveTheSameKey() {
        String client = "ab".repeat(32);
        String server = "cd".repeat(32);

        assertThat(token.appProof(client, server)).hasSize(64).isEqualTo(token.appProof(client, server))
                .isNotEqualTo(token.appProof(server, client));
        assertThat(token.sessionKey(client, server)).hasSize(32).isEqualTo(token.sessionKey(client, server))
                .isNotEqualTo(token.sessionKey(client, "ef".repeat(32)));
        assertThat(java.util.HexFormat.of().formatHex(token.sessionKey(client, server)))
                .as("the key is not the proof").isNotEqualTo(token.appProof(client, server));
    }

    private static MockServerHttpRequest.BaseBuilder<?> bridgeRequest(String nonce, String proof) {
        MockServerHttpRequest.BaseBuilder<?> request = MockServerHttpRequest.get("/ws/bridge")
                .header(HttpHeaders.HOST, "127.0.0.1:8790").header(LocalOnlyWebFilter.NONCE_HEADER, nonce);
        return proof == null ? request : request.header(LocalOnlyWebFilter.PROOF_HEADER, proof);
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
