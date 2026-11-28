package com.triage.agent.bridge.adapters.inbound;

import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.WebSocketSession;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.ports.inbound.BridgeInboundPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Streams one prompt's {@link PromptEvent}s as JSON text frames over {@code /ws/prompts/{id}},
 * replayed from the start, then closes.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PromptWebSocketHandler implements WebSocketHandler {

    private final BridgeInboundPort useCase;
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Void> handle(WebSocketSession session) {
        String path = session.getHandshakeInfo().getUri().getPath();
        String id = path.substring(path.lastIndexOf('/') + 1);
        Flux<PromptEvent> events = useCase.events(id)
                .onErrorResume(error -> Flux.just(new PromptEvent.Error("unknown_prompt",
                        "This prompt is no longer available. Send it again.")));
        return session.send(events.map(this::toJson).map(session::textMessage))
                .doOnSubscribe(s -> log.debug("prompt ws open id={}", id))
                .doFinally(signal -> log.debug("prompt ws close id={} signal={}", id, signal));
    }

    private String toJson(PromptEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            return "{\"type\":\"error\",\"code\":\"serialization\",\"message\":\"Could not serialise an event.\"}";
        }
    }
}
