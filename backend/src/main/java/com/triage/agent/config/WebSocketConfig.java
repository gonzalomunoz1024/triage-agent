package com.triage.agent.config;

import java.util.Map;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy;

import reactor.netty.http.server.WebsocketServerSpec;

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

    /**
     * The extension sends its tool list (names, descriptions and schemas) in one frame, which is
     * larger than the 64 KB default.
     */
    static final int MAX_FRAME_BYTES = 8 * 1024 * 1024;

    @Bean
    public WebSocketHandlerAdapter webSocketHandlerAdapter() {
        ReactorNettyRequestUpgradeStrategy strategy = new ReactorNettyRequestUpgradeStrategy(
                () -> WebsocketServerSpec.builder().maxFramePayloadLength(MAX_FRAME_BYTES));
        return new WebSocketHandlerAdapter(new HandshakeWebSocketService(strategy));
    }
}
