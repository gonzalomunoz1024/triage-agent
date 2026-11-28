package com.triage.agent.workspace.adapters.inbound;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

@RestController
@RequiredArgsConstructor
@RequestMapping("/v1")
public class RestControllerWorkspaceAdapter {

    private final WorkspaceInboundPort useCase;

    @GetMapping("/workspace")
    public Mono<WorkspaceStatus> status() {
        return useCase.status();
    }

    /**
     * @param repo   a clone URL, {@code owner/name}, or the name of a repository already there
     * @param branch a branch to switch to; may be left out
     * @param update also fast-forward to the remote
     */
    public record UseRepo(String repo, String branch, boolean update) {
    }

    /**
     * Clones the repository into the workspace, or reuses it when it is already there. The person
     * asked for it by clicking, so nothing here waits for an approval. Answers once git is done,
     * which for a first clone can take minutes.
     */
    @PostMapping(value = "/workspace/repos", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<RepoResult> use(@RequestBody UseRepo request) {
        return useCase.use(request.repo(), request.branch(), request.update())
                // git said no: not a fault of this app, and not a malformed request either
                .onErrorMap(IllegalStateException.class,
                        error -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, error.getMessage()));
    }

    /** The branches of one repository in the workspace. {@code refresh=true} fetches first, whatever its age. */
    @GetMapping("/workspace/repos/{name}/branches")
    public Mono<RepoBranches> branches(@PathVariable String name, @RequestParam(defaultValue = "false") boolean refresh) {
        return useCase.branches(name, refresh)
                .onErrorMap(IllegalArgumentException.class,
                        error -> new ResponseStatusException(HttpStatus.NOT_FOUND, error.getMessage()))
                .onErrorMap(IllegalStateException.class,
                        error -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, error.getMessage()));
    }
}
