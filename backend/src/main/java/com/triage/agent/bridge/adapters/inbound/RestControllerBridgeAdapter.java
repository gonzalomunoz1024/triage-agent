package com.triage.agent.bridge.adapters.inbound;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.SessionDetail;
import com.triage.agent.bridge.domain.SessionList;
import com.triage.agent.bridge.domain.Toolset;
import com.triage.agent.bridge.ports.inbound.BridgeInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
@RequestMapping("/v1")
// note: BridgeInboundPort.events is served by PromptWebSocketHandler, so this REST controller
// maps the remaining operations without implementing the interface itself
public class RestControllerBridgeAdapter {

    private final BridgeInboundPort useCase;

    @GetMapping("/bridge/status")
    public BridgeStatus status() {
        return useCase.status();
    }

    @PostMapping("/agents/refresh")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> refreshAgents() {
        return useCase.refreshAgents();
    }

    @GetMapping("/toolsets")
    public List<Toolset> toolsets() {
        return useCase.toolsets();
    }

    @PostMapping(value = "/prompts", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<PromptAccepted> submit(@RequestBody PromptRequest request) {
        return useCase.submit(request);
    }

    @GetMapping("/sessions")
    public Mono<SessionList> sessions() {
        return useCase.sessions();
    }

    @GetMapping("/sessions/{id}")
    public Mono<SessionDetail> session(@PathVariable String id) {
        return useCase.session(id);
    }

    @DeleteMapping("/sessions/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> forget(@PathVariable String id) {
        return useCase.forget(id);
    }

    @PostMapping("/prompts/{id}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> cancel(@PathVariable String id) {
        return useCase.cancel(id);
    }

    /** The person's answer to "may this tool call run?". */
    public record Decision(boolean approve) {
    }

    @PostMapping(value = "/prompts/{id}/approvals/{callId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> decide(@PathVariable String id, @PathVariable String callId, @RequestBody Decision decision) {
        return useCase.decide(id, callId, decision.approve());
    }

    /** The person's answer to a question the model asked them. */
    public record Answer(String answer) {
    }

    @PostMapping(value = "/prompts/{id}/answers/{callId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> answer(@PathVariable String id, @PathVariable String callId, @RequestBody Answer answer) {
        return useCase.answer(id, callId, answer.answer());
    }
}
