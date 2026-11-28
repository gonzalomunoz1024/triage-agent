package com.triage.agent.cluster.adapters.inbound;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.LoginResult;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
@RequestMapping("/v1")
// note: ClusterInboundPort.runReadOnly is reached by agents through OcToolbeltAdapter, never over
// REST, so a web page cannot ask the app to run a command. The one command this controller starts
// is a sign-in, whose shape the use case fixes.
public class RestControllerClusterAdapter {

    private final ClusterInboundPort useCase;

    /** {@code check=true} also asks each cluster whether the login still works. */
    @GetMapping("/clusters")
    public Mono<ClusterStatus> status(@RequestParam(defaultValue = "false") boolean check) {
        return useCase.status(check);
    }

    /**
     * @param server  the cluster's API URL, to sign in through the browser
     * @param command the whole line from the web console's "Copy login command", instead of a URL
     */
    public record LoginRequest(String server, String command) {
    }

    /** Signs in to a cluster. Answers when {@code oc login} has ended, which for a browser sign-in can take minutes. */
    @PostMapping(value = "/clusters/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<LoginResult> login(@RequestBody LoginRequest request) {
        String input = request.command() != null && !request.command().isBlank() ? request.command() : request.server();
        return useCase.login(input)
                .onErrorMap(IllegalArgumentException.class,
                        error -> new ResponseStatusException(HttpStatus.BAD_REQUEST, error.getMessage()))
                .onErrorMap(IllegalStateException.class,
                        error -> new ResponseStatusException(HttpStatus.CONFLICT, error.getMessage()));
    }
}
