package com.triage.agent.config;

import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Mono;

/**
 * Central error mapping: IllegalArgumentException -> 400, ResponseStatusException -> its status,
 * everything else -> 500. Every error body is {@code {"error": "..."}}, in words a person can act
 * on where the app knows what went wrong.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    static final String TOO_LARGE = "This message is larger than the app takes at once. "
            + "Send fewer or smaller pictures.";

    @ExceptionHandler(IllegalArgumentException.class)
    public Mono<ResponseEntity<Map<String, String>>> handleBadRequest(IllegalArgumentException ex) {
        return Mono.just(ResponseEntity.badRequest().body(Map.of("error", safe(ex.getMessage()))));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public Mono<ResponseEntity<Map<String, String>>> handleStatus(ResponseStatusException ex) {
        // more than the app reads at once: the framework gives no reason a person could act on
        String reason = ex.getStatusCode().value() == HttpStatus.PAYLOAD_TOO_LARGE.value()
                ? TOO_LARGE : safe(ex.getReason());
        return Mono.just(ResponseEntity.status(ex.getStatusCode()).body(Map.of("error", reason)));
    }

    @ExceptionHandler(Exception.class)
    public Mono<ResponseEntity<Map<String, String>>> handleGeneric(Exception ex) {
        return Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("error", safe(ex.getMessage()))));
    }

    private static String safe(String msg) {
        return msg == null ? "unexpected error" : msg;
    }
}
