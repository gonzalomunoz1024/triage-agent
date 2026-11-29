package com.triage.agent.watch.adapters.inbound;

import java.util.NoSuchElementException;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.watch.domain.LogPage;
import com.triage.agent.watch.domain.Signal;
import com.triage.agent.watch.domain.SignalDetail;
import com.triage.agent.watch.domain.WatchBoard;
import com.triage.agent.watch.domain.WatchRequest;
import com.triage.agent.watch.domain.WatchView;
import com.triage.agent.watch.ports.inbound.WatchInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Log monitoring over REST. A watch names a cluster login and a namespace; the commands it runs are
 * fixed by the use case and pass the read-only policy, so nothing here lets a page choose a command.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/v1")
public class RestControllerWatchAdapter {

    private final WatchInboundPort useCase;

    @GetMapping("/watches")
    public Mono<WatchBoard> board() {
        return useCase.board();
    }

    /** Starts a watch. Answers when it has looked once, which takes a few seconds. */
    @PostMapping(value = "/watches", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<WatchView> add(@RequestBody WatchRequest request) {
        return useCase.add(request);
    }

    @DeleteMapping("/watches/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> remove(@PathVariable String id) {
        return useCase.remove(id).onErrorMap(NoSuchElementException.class, RestControllerWatchAdapter::notFound);
    }

    public record Pause(boolean paused) {
    }

    @PostMapping(value = "/watches/{id}/pause", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<WatchView> pause(@PathVariable String id, @RequestBody Pause pause) {
        return useCase.pause(id, pause.paused())
                .onErrorMap(NoSuchElementException.class, RestControllerWatchAdapter::notFound);
    }

    /** Looks now. Answers when the look has ended. */
    @PostMapping("/watches/{id}/check")
    public Mono<WatchView> check(@PathVariable String id) {
        return useCase.check(id).onErrorMap(NoSuchElementException.class, RestControllerWatchAdapter::notFound);
    }

    /**
     * @param after only lines numbered higher than this, which is the {@code last} of the page before
     * @param pod   only this pod's lines
     */
    @GetMapping("/watches/{id}/logs")
    public Mono<LogPage> logs(@PathVariable String id, @RequestParam(defaultValue = "0") long after,
            @RequestParam(required = false) String pod) {
        return useCase.logs(id, after, pod)
                .onErrorMap(NoSuchElementException.class, RestControllerWatchAdapter::notFound);
    }

    /** A signal with the message a session about it starts from. */
    @GetMapping("/signals/{id}")
    public Mono<SignalDetail> signal(@PathVariable String id) {
        return useCase.signal(id).onErrorMap(NoSuchElementException.class, RestControllerWatchAdapter::notFound);
    }

    /**
     * @param state   {@code open}, {@code triaged} or {@code dismissed}
     * @param session the session started from the signal, with {@code triaged}
     */
    public record Mark(String state, String session) {
    }

    @PostMapping(value = "/signals/{id}/state", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Signal> mark(@PathVariable String id, @RequestBody Mark mark) {
        return useCase.mark(id, mark.state(), mark.session())
                .onErrorMap(NoSuchElementException.class, RestControllerWatchAdapter::notFound);
    }

    private static ResponseStatusException notFound(NoSuchElementException error) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, error.getMessage());
    }
}
