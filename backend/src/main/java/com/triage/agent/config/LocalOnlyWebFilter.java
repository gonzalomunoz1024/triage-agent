package com.triage.agent.config;

import java.net.URI;
import java.util.Set;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Keeps the app private to this machine and this user even though it listens on a TCP port.
 * <ul>
 *   <li>Host must be loopback, which stops DNS-rebinding from a web page.</li>
 *   <li>A browser Origin, when present, must be loopback, which stops other sites calling the API
 *       or opening its WebSockets.</li>
 *   <li>{@code /ws/bridge} needs the pairing token and must not come from a browser at all.</li>
 * </ul>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
public class LocalOnlyWebFilter implements WebFilter {

    static final String BRIDGE_PATH = "/ws/bridge";
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "[::1]", "::1");
    private static final String BEARER = "Bearer ";
    /** Protocol 2 handshake headers: the extension's nonce and its HMAC proof. No token is sent. */
    public static final String NONCE_HEADER = "X-Triage-Nonce";
    public static final String PROOF_HEADER = "X-Triage-Proof";

    private final BridgeToken token;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        if (!isLoopbackHost(headers.getFirst(HttpHeaders.HOST))) {
            return reject(exchange, HttpStatus.FORBIDDEN);
        }
        String origin = headers.getOrigin();
        if (BRIDGE_PATH.equals(exchange.getRequest().getPath().value())) {
            if (origin != null) {
                return reject(exchange, HttpStatus.FORBIDDEN);
            }
            if (!bridgeAuthenticated(headers)) {
                return reject(exchange, HttpStatus.UNAUTHORIZED);
            }
        } else if (origin != null && !isLoopbackOrigin(origin)) {
            return reject(exchange, HttpStatus.FORBIDDEN);
        }
        return chain.filter(exchange);
    }

    /**
     * A current extension sends a nonce and a proof. Extensions up to 0.0.2 sent the token itself;
     * they are still let in, to chat only, so the page can tell the person to update.
     */
    private boolean bridgeAuthenticated(HttpHeaders headers) {
        String nonce = headers.getFirst(NONCE_HEADER);
        if (nonce != null) {
            return token.clientProofMatches(nonce, headers.getFirst(PROOF_HEADER));
        }
        String authorization = headers.getFirst(HttpHeaders.AUTHORIZATION);
        return authorization != null && authorization.startsWith(BEARER)
                && token.matches(authorization.substring(BEARER.length()).trim());
    }

    static boolean isLoopbackHost(String hostHeader) {
        if (hostHeader == null || hostHeader.isBlank()) {
            return false;
        }
        String host = hostHeader.trim().toLowerCase();
        // strip the port, taking care of bracketed IPv6 literals such as [::1]:8790
        int portSeparator = host.startsWith("[") ? host.indexOf("]:") + 1 : host.lastIndexOf(':');
        if (portSeparator > 0) {
            host = host.substring(0, portSeparator);
        }
        return LOOPBACK.contains(host);
    }

    static boolean isLoopbackOrigin(String origin) {
        try {
            String host = URI.create(origin).getHost();
            return host != null && LOOPBACK.contains(host.toLowerCase());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static Mono<Void> reject(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }
}
