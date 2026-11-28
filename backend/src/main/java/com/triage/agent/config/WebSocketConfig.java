package com.triage.agent.config;

import java.util.Map;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;

import com.triage.agent.bridge.adapters.inbound.PromptWebSocketHandler;
import com.triage.agent.bridge.adapters.outbound.VsCodeBridgeAdapter;

/**
 * Maps the two reactive WebSocket endpoints: {@code /ws/bridge} (the VS Code extension dials in)
 * and {@code /ws/prompts/{id}} (the UI follows one prompt's events).
 */
@Configuration
public class WebSocketConfig {

    @Bean
    public SimpleUrlHandlerMapping webSocketMapping(VsCodeBridgeAdapter bridge, PromptWebSocketHandler prompts) {
        Map<String, WebSocketHandler> handlers = Map.of(
                "/ws/bridge", bridge,
                "/ws/prompts/{id}", prompts);
        SimpleUrlHandlerMapping mapping = new SimpleUrlHandlerMapping();
        mapping.setUrlMap(handlers);
        mapping.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return mapping;
    }

    @Bean
    public WebSocketHandlerAdapter webSocketHandlerAdapter() {
        return new WebSocketHandlerAdapter();
    }
}
