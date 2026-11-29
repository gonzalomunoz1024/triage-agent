package com.triage.agent.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.PayloadTooLargeException;
import org.springframework.web.server.ResponseStatusException;

class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void aMessageTooLargeToReadIsRefusedInWords() {
        ResponseEntity<Map<String, String>> answer = handler
                .handleStatus(new PayloadTooLargeException(new IllegalStateException("limit"))).block();

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
        assertThat(answer.getBody()).containsEntry("error",
                "This message is larger than the app takes at once. Send fewer or smaller pictures.");
    }

    @Test
    void anotherStatusKeepsItsOwnReason() {
        ResponseEntity<Map<String, String>> answer = handler
                .handleStatus(new ResponseStatusException(HttpStatus.NOT_FOUND, "No such session.")).block();

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(answer.getBody()).containsEntry("error", "No such session.");
    }
}
