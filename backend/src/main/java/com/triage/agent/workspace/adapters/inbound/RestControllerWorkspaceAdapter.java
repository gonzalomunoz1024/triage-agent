package com.triage.agent.workspace.adapters.inbound;

import java.util.List;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.workspace.application.WorkspaceChanges;
import com.triage.agent.workspace.application.WorkspacePullRequests;
import com.triage.agent.workspace.application.WorkspaceUploads;
import com.triage.agent.workspace.domain.Changes;
import com.triage.agent.workspace.domain.PullRequestPlan;
import com.triage.agent.workspace.domain.PullRequestStep;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

@RestController
@RequiredArgsConstructor
@RequestMapping("/v1")
public class RestControllerWorkspaceAdapter {

    private final WorkspaceInboundPort useCase;
    private final WorkspaceUploads uploads;
    private final WorkspaceChanges changes;
    private final WorkspacePullRequests pullRequests;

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

    /**
     * What is different in repositories of the workspace right now, compared with their last
     * commit. {@code repo} names a folder and can be given more than once; {@code diffs=false}
     * leaves the changed lines out and keeps the counts. A name that is not a repository there is
     * answered with a sentence saying so, in its place in the list, not with an error: the page
     * asks for several at once, and one that is gone must not hide the others.
     */
    @GetMapping("/workspace/changes")
    public Mono<Changes> changes(@RequestParam MultiValueMap<String, String> query) {
        // read as they were sent: a name with a comma in it stays one name
        List<String> names = query.getOrDefault("repo", List.of());
        boolean diffs = !"false".equalsIgnoreCase(query.getFirst("diffs"));
        return changes.changes(names, diffs);
    }

    /**
     * Where one repository stands on the way to a pull request: what is not committed, what is not
     * pushed, and where the request is created once the branch is on the server. A name that is
     * not a repository in the workspace is answered with a sentence in {@code problem}, as the
     * changes are.
     */
    @GetMapping("/workspace/repos/{name}/pull-request")
    public Mono<PullRequestPlan> pullRequest(@PathVariable String name) {
        return pullRequests.plan(name);
    }

    /**
     * @param branch  the name of the new branch, or of the branch the app made earlier
     * @param message the commit message: a first line, and after an empty line the rest
     * @param files   the changed files to commit, as paths from the repository's folder down
     */
    public record CommitFiles(String branch, String message, List<String> files) {
    }

    /**
     * Commits the chosen files of one repository onto a branch of its own, made now when the
     * repository is still on the branch the work started from. The person asked for it by
     * clicking. Whatever is refused, and whatever git says no to, comes back as an answer with
     * {@code done} false and a sentence, not as an error.
     */
    @PostMapping("/workspace/repos/{name}/commit")
    public Mono<PullRequestStep> commit(@PathVariable String name, @RequestBody(required = false) CommitFiles request) {
        // a call with nothing in it is refused in words like any other, not with an error
        CommitFiles asked = request == null ? new CommitFiles(null, null, null) : request;
        return pullRequests.commit(name, asked.branch(), asked.message(), asked.files());
    }

    /**
     * Pushes the branch the app made for a pull request to origin, with the person's own git
     * login. This is the one step that leaves the machine, and it runs only on this call. The
     * answer's plan then carries the address where the request is created in a browser.
     */
    @PostMapping("/workspace/repos/{name}/push")
    public Mono<PullRequestStep> push(@PathVariable String name) {
        return pullRequests.push(name);
    }

    /** A picture the person attached to a prompt, as it was saved, for the page to show it again. */
    @GetMapping("/workspace/uploads/{file}")
    public Mono<ResponseEntity<Resource>> upload(@PathVariable String file) {
        return Mono.fromCallable(() -> uploads.find(file))
                .subscribeOn(Schedulers.boundedElastic())
                .map(found -> found.orElseThrow(
                        () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such picture.")))
                .map(path -> ResponseEntity.ok()
                        .contentType(MediaType.parseMediaType(WorkspaceUploads.mimeTypeOf(path)))
                        .header("Content-Disposition", ContentDisposition.inline()
                                .filename(path.getFileName().toString()).build().toString())
                        .header("X-Content-Type-Options", "nosniff")
                        // a saved picture never changes: one of the same name gets a number after it
                        .header("Cache-Control", "private, max-age=86400")
                        .<Resource>body(new FileSystemResource(path)));
    }
}
