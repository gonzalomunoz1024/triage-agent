package com.triage.agent.devin.adapters.inbound;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.DevinStatus;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.Playbook;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.devin.ports.inbound.DevinTriageInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** The Devin flow's HTTP API for the page. Loopback only, like the rest of the app. */
@RestController
@RequiredArgsConstructor
@RequestMapping("/v1/devin")
public class RestControllerDevinAdapter {

    static final Duration HEARTBEAT = Duration.ofSeconds(15);

    private final DevinTriageInboundPort useCase;

    public record PreviewRequest(List<RepoTarget> repos) {
    }

    public record MessageRequest(String message) {
    }

    @GetMapping("/status")
    public Mono<DevinStatus> status(@RequestParam(defaultValue = "false") boolean check) {
        return useCase.status(check);
    }

    @GetMapping("/playbooks")
    public Mono<List<Playbook>> playbooks() {
        return useCase.playbooks();
    }

    @PostMapping("/playbooks/preview")
    public Playbook preview(@RequestBody PreviewRequest request) {
        return useCase.previewPlaybook(request.repos() == null ? List.of() : request.repos());
    }

    @PostMapping("/triages")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Mono<DevinTriage> start(@RequestBody DevinTriageRequest request) {
        return useCase.start(request);
    }

    @GetMapping("/triages")
    public List<DevinTriage> list() {
        return useCase.list();
    }

    @GetMapping("/triages/{id}")
    public Mono<DevinTriage> get(@PathVariable String id) {
        return useCase.get(id).switchIfEmpty(Mono.error(notFound(id)));
    }

    /** The triage now, then on every change. A comment every 15 seconds keeps the stream open. */
    @GetMapping(path = "/triages/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<DevinTriage>> events(@PathVariable String id) {
        Flux<ServerSentEvent<DevinTriage>> changes = useCase.watch(id)
                .map(triage -> ServerSentEvent.builder(triage).event("triage").build());
        Flux<ServerSentEvent<DevinTriage>> heartbeat = Flux.interval(HEARTBEAT)
                .map(tick -> ServerSentEvent.<DevinTriage>builder().comment("keep-alive").build());
        return Flux.merge(changes, heartbeat);
    }

    @PostMapping("/triages/{id}/launch")
    public Mono<DevinTriage> launch(@PathVariable String id) {
        return useCase.launch(id);
    }

    @PostMapping("/triages/{id}/messages")
    public Mono<DevinTriage> message(@PathVariable String id, @RequestBody MessageRequest request) {
        return useCase.message(id, request.message());
    }

    @PostMapping("/triages/{id}/cancel")
    public Mono<DevinTriage> cancel(@PathVariable String id) {
        return useCase.cancel(id);
    }

    @PostMapping("/triages/{id}/refresh")
    public Mono<DevinTriage> refresh(@PathVariable String id) {
        return useCase.refresh(id);
    }

    /** A gathered file, exactly as it was (or will be) uploaded. */
    @GetMapping("/triages/{id}/evidence/{name}")
    public Mono<ResponseEntity<Resource>> evidence(@PathVariable String id, @PathVariable String name,
            @RequestParam(defaultValue = "false") boolean download) {
        return useCase.evidenceFile(id, name)
                .map(path -> ResponseEntity.ok()
                        .contentType(mediaType(path))
                        .header("Content-Disposition", ContentDisposition.builder(download ? "attachment" : "inline")
                                .filename(path.getFileName().toString()).build().toString())
                        .header("X-Content-Type-Options", "nosniff")
                        .<Resource>body(new FileSystemResource(path)))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "No such file.")));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, String>> conflict(IllegalStateException error) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", String.valueOf(error.getMessage())));
    }

    @ExceptionHandler(DevinApiException.class)
    public ResponseEntity<Map<String, String>> devin(DevinApiException error) {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", "Devin: " + error.getMessage() + (error.status() > 0 ? " (" + error.status()
                        + ")" : "")));
    }

    private static MediaType mediaType(Path path) {
        String name = path.getFileName().toString();
        if (name.endsWith(".zip")) {
            return MediaType.parseMediaType("application/zip");
        }
        if (name.endsWith(".png")) {
            return MediaType.IMAGE_PNG;
        }
        if (name.endsWith(".jpg")) {
            return MediaType.IMAGE_JPEG;
        }
        if (name.endsWith(".gif")) {
            return MediaType.IMAGE_GIF;
        }
        if (name.endsWith(".webp")) {
            return MediaType.parseMediaType("image/webp");
        }
        if (name.endsWith(".md")) {
            return MediaType.parseMediaType("text/markdown;charset=UTF-8");
        }
        return MediaType.parseMediaType("text/plain;charset=UTF-8");
    }

    private static ResponseStatusException notFound(String id) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "No triage " + id);
    }
}
