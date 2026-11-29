package com.triage.agent.project.adapters.inbound;

import java.util.NoSuchElementException;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.project.domain.Project;
import com.triage.agent.project.domain.ProjectDraft;
import com.triage.agent.project.domain.ProjectList;
import com.triage.agent.project.ports.inbound.ProjectInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Saved projects over REST. A refusal comes back as {@code {"error": "..."}} in words the page
 * shows as they are: 400 for a draft to change, 404 for a project that is gone, 409 for a name
 * another project has.
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/v1")
public class RestControllerProjectAdapter {

    private final ProjectInboundPort useCase;

    @GetMapping("/projects")
    public Mono<ProjectList> list() {
        return useCase.list();
    }

    @PostMapping(value = "/projects", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<Project> create(@RequestBody ProjectDraft draft) {
        return useCase.create(draft);
    }

    @PutMapping(value = "/projects/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Project> update(@PathVariable String id, @RequestBody ProjectDraft draft) {
        return useCase.update(id, draft).onErrorMap(NoSuchElementException.class, RestControllerProjectAdapter::notFound);
    }

    @DeleteMapping("/projects/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> delete(@PathVariable String id) {
        return useCase.delete(id).onErrorMap(NoSuchElementException.class, RestControllerProjectAdapter::notFound);
    }

    private static ResponseStatusException notFound(NoSuchElementException error) {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, error.getMessage());
    }
}
