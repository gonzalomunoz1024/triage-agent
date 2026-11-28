package com.triage.agent.devin.adapters.outbound;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import com.fasterxml.jackson.databind.JsonNode;
import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.DevinApiException;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * The bearer token for Devin calls, the same way Atlas gets it: an OAuth2 client-credentials token
 * when a token endpoint is configured (cached, and renewed a minute before it expires), otherwise
 * the static token. {@link #invalidate()} drops the cached token after a 401 so the next call gets
 * a fresh one. Token values are never logged.
 */
@Slf4j
@Component
public class DevinTokenProvider {

    static final Duration RENEW_EARLY = Duration.ofSeconds(60);
    static final long DEFAULT_EXPIRES_IN = 3600;

    private record Cached(String value, Instant expires) {
    }

    private final DevinProperties properties;
    private final WebClient http;
    private final Clock clock;
    private final AtomicReference<Cached> cached = new AtomicReference<>();
    private final AtomicReference<Mono<Cached>> inFlight = new AtomicReference<>();

    public DevinTokenProvider(DevinProperties properties, WebClient.Builder builder, Clock clock) {
        this.properties = properties;
        this.http = DevinTrust.apply(builder, properties).build();
        this.clock = clock;
    }

    public Mono<String> token() {
        if (!properties.oauth().configured()) {
            return properties.token() == null
                    ? Mono.error(new DevinApiException(401, "No Devin credentials are set."))
                    : Mono.just(properties.token());
        }
        Cached current = cached.get();
        if (current != null && clock.instant().isBefore(current.expires().minus(RENEW_EARLY))) {
            return Mono.just(current.value());
        }
        // concurrent callers share one token request
        Mono<Cached> request = inFlight.updateAndGet(existing -> existing != null ? existing
                : fetch().doOnNext(cached::set).doFinally(signal -> inFlight.set(null)).cache());
        return request.map(Cached::value);
    }

    public void invalidate() {
        cached.set(null);
    }

    public boolean renewable() {
        return properties.oauth().configured();
    }

    private Mono<Cached> fetch() {
        DevinProperties.OAuth oauth = properties.oauth();
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("grant_type", "client_credentials");
        form.add("client_id", oauth.clientId());
        form.add("client_secret", oauth.clientSecret());
        if (oauth.scope() != null) {
            form.add("scope", oauth.scope());
        }
        return http.post().uri(oauth.tokenUrl())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON)
                .body(BodyInserters.fromFormData(form))
                .retrieve()
                .bodyToMono(JsonNode.class)
                .timeout(properties.requestTimeout())
                .map(body -> {
                    String value = body.path("access_token").asText("");
                    if (value.isEmpty()) {
                        throw new DevinApiException(401, "The token endpoint answered without an access_token.");
                    }
                    long seconds = body.path("expires_in").asLong(DEFAULT_EXPIRES_IN);
                    log.info("got a Devin access token, valid for {} seconds", seconds);
                    return new Cached(value, clock.instant().plusSeconds(seconds <= 0 ? DEFAULT_EXPIRES_IN : seconds));
                })
                .onErrorMap(WebClientResponseException.class, error -> new DevinApiException(
                        error.getStatusCode().value() == 400 ? 401 : error.getStatusCode().value(),
                        "The token endpoint refused the client credentials (" + error.getStatusCode().value() + ")."))
                .onErrorMap(WebClientRequestException.class, error -> new DevinApiException(0,
                        "Could not reach the token endpoint: "
                                + DevinHttpAdapter.connectionProblem(error.getMostSpecificCause())))
                .onErrorMap(java.util.concurrent.TimeoutException.class, error -> new DevinApiException(0,
                        "The token endpoint did not answer within " + properties.requestTimeout().toSeconds()
                                + " seconds."));
    }
}
