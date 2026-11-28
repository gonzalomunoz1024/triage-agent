package com.triage.agent.cluster.adapters.inbound;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
@RequestMapping("/v1")
// note: ClusterInboundPort.runReadOnly is reached by agents through OcToolbeltAdapter, never over
// REST, so a web page cannot ask the app to run a command
public class RestControllerClusterAdapter {

    private final ClusterInboundPort useCase;

    /** {@code check=true} also asks each cluster whether the login still works. */
    @GetMapping("/clusters")
    public Mono<ClusterStatus> status(@RequestParam(defaultValue = "false") boolean check) {
        return useCase.status(check);
    }
}
