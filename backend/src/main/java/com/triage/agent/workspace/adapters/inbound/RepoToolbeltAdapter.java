package com.triage.agent.workspace.adapters.inbound;

import java.util.List;
import java.util.Map;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;
import com.triage.agent.bridge.ports.outbound.WorkFolderPort;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Offers the workspace to agents as two tools: {@code list_repos} and {@code use_repo}. It also
 * tells the bridge that shell commands run in the workspace folder. From the workspace slice's
 * side this is an inbound adapter, from the bridge's side it is a toolbelt.
 */
@Slf4j
@Component
@Order(2)
@RequiredArgsConstructor
public class RepoToolbeltAdapter implements ToolbeltPort, WorkFolderPort {

    public static final String ID = "repos";
    static final String LIST_REPOS = "list_repos";
    static final String USE_REPO = "use_repo";
    static final int MAX_REPOS_IN_INSTRUCTIONS = 30;

    private static final ToolDefinition LIST = new ToolDefinition(
            LIST_REPOS,
            "Lists the git repositories in the Triage Agent workspace folder on the user's machine: each one's folder, "
                    + "branch, last commit, and whether it has uncommitted changes or is behind its remote.",
            Map.of("type", "object", "properties", Map.of()));

    private static final ToolDefinition USE = new ToolDefinition(
            USE_REPO,
            "Makes a git repository available in the workspace folder and returns its folder. If the repository is "
                    + "already there it is reused and fetched; if not, it is cloned. Always use this instead of "
                    + "running git clone. Afterwards run commands in it by passing the returned folder as cwd.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "repo", Map.of("type", "string", "description",
                                    "The repository: a clone URL (https://… or git@host:owner/name.git), owner/name, "
                                            + "or just the name of a repository already in the workspace."),
                            "branch", Map.of("type", "string", "description",
                                    "A branch to switch to. Leave out to keep the branch that is checked out."),
                            "update", Map.of("type", "boolean", "description",
                                    "true to fast-forward the branch to its remote. Local changes are never overwritten.")),
                    "required", List.of("repo")));

    private final WorkspaceInboundPort workspace;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String label() {
        return "Repositories";
    }

    @Override
    public String description() {
        return "The model can list the repositories in your workspace folder, and clone one that is not there yet.";
    }

    @Override
    public List<ToolDefinition> tools() {
        return List.of(LIST, USE);
    }

    @Override
    public int maxToolRounds() {
        return 20;
    }

    @Override
    public String workFolder() {
        try {
            return workspace.directory().toString();
        } catch (RuntimeException e) {
            log.warn("no workspace folder: {}", e.getMessage());
            return null;
        }
    }

    @Override
    public Mono<String> instructions() {
        return workspace.status().map(RepoToolbeltAdapter::instructionsFor);
    }

    static String instructionsFor(WorkspaceStatus status) {
        StringBuilder text = new StringBuilder("""
                The user keeps the git repositories for triage in one workspace folder, %s, one sub-folder per \
                repository.
                - list_repos shows what is there. use_repo makes a repository available: it reuses the folder when \
                the repository is already there and clones it when it is not. Never run git clone yourself.
                - When the user names a service or repository, call use_repo for it before you read its code.
                - Shell commands start in the workspace folder. To run one inside a repository, pass that \
                repository's folder name as cwd.
                """.formatted(status.directory()));
        if (!status.gitAvailable()) {
            text.append("Note: git is not installed on the user's machine, so repositories cannot be cloned. Say so.\n");
        } else if (status.repos().isEmpty()) {
            text.append("The workspace is empty. If the question needs code and no repository is named, ask which one.\n");
        } else {
            text.append("In the workspace now:\n");
            status.repos().stream().limit(MAX_REPOS_IN_INSTRUCTIONS).forEach(repo -> text.append("- ")
                    .append(repo.name())
                    .append(repo.branch() == null ? "" : " (" + repo.branch() + ")")
                    .append('\n'));
            if (status.repos().size() > MAX_REPOS_IN_INSTRUCTIONS) {
                text.append("- and ").append(status.repos().size() - MAX_REPOS_IN_INSTRUCTIONS)
                        .append(" more: call list_repos to see them\n");
            }
        }
        return text.toString().strip();
    }

    @Override
    public ToolRisk risk(String name, Map<String, Object> input) {
        if (!USE_REPO.equals(name)) {
            return ToolRisk.none();
        }
        try {
            RepoPlan plan = workspace.plan(text(input, "repo"));
            // a host the person has never cloned from could be anyone's server, and the URL itself
            // can carry data out, so auto-run does not cover it
            return plan.clonesFromNewHost()
                    ? ToolRisk.alwaysAsk("It clones from " + plan.host() + ", which this workspace has not used before")
                    : ToolRisk.none();
        } catch (RuntimeException e) {
            // the call itself will explain what is wrong; there is nothing to approve
            return ToolRisk.none();
        }
    }

    @Override
    public Mono<ToolOutput> call(String name, Map<String, Object> input) {
        if (LIST_REPOS.equals(name)) {
            return workspace.status().map(status -> ToolOutput.ok(describe(status)));
        }
        if (USE_REPO.equals(name)) {
            Object update = input == null ? null : input.get("update");
            boolean wantsUpdate = Boolean.TRUE.equals(update) || "true".equalsIgnoreCase(String.valueOf(update));
            return workspace.use(text(input, "repo"), text(input, "branch"), wantsUpdate)
                    .map(result -> new ToolOutput(describe(result), result.ok() ? ToolOutput.OK : ToolOutput.FAILED))
                    .onErrorResume(error -> error instanceof IllegalArgumentException || error instanceof IllegalStateException,
                            error -> Mono.just(ToolOutput.failed(error.getMessage())));
        }
        return Mono.error(new IllegalArgumentException("Unknown tool: " + name));
    }

    /** Models do not always follow the schema: accept {@code repo}, {@code url} or {@code name}. */
    private static String text(Map<String, Object> input, String key) {
        if (input == null) {
            return null;
        }
        Object value = input.get(key);
        if (value == null && "repo".equals(key)) {
            value = input.containsKey("url") ? input.get("url") : input.get("name");
        }
        return value == null ? null : String.valueOf(value);
    }

    static String describe(WorkspaceStatus status) {
        StringBuilder text = new StringBuilder("Workspace folder: ").append(status.directory()).append('\n');
        if (status.problem() != null) {
            text.append(status.problem()).append('\n');
        }
        if (status.repos().isEmpty()) {
            text.append("There are no repositories in it yet. use_repo clones one into it.");
            return text.toString();
        }
        text.append(status.repos().size() == 1 ? "1 repository:" : status.repos().size() + " repositories:");
        for (Repo repo : status.repos()) {
            text.append("\n- ").append(repo.name()).append(": ").append(state(repo));
            if (repo.origin() != null) {
                text.append("; origin ").append(repo.origin());
            }
        }
        return text.toString();
    }

    static String describe(RepoResult result) {
        Repo repo = result.repo();
        StringBuilder text = new StringBuilder();
        text.append("Repository ").append(repo.name()).append(result.cloned() ? " was cloned.\n" : " is ready.\n");
        text.append("Folder: ").append(repo.path()).append('\n');
        if (repo.origin() != null) {
            text.append("Origin: ").append(repo.origin()).append('\n');
        }
        text.append("State: ").append(state(repo)).append('\n');
        result.notes().forEach(note -> text.append(note).append('\n'));
        if (!result.ok()) {
            text.append("Not everything that was asked for could be done; see above.\n");
        }
        return text.toString().strip();
    }

    private static String state(Repo repo) {
        StringBuilder text = new StringBuilder();
        text.append(repo.branch() == null ? "no branch checked out" : "branch " + repo.branch());
        if (repo.commit() != null) {
            text.append(" at ").append(repo.commit());
            if (repo.subject() != null) {
                text.append(" \"").append(repo.subject()).append('"');
            }
            if (repo.committedAt() != null && repo.committedAt().length() >= 10) {
                text.append(" (").append(repo.committedAt(), 0, 10).append(')');
            }
        } else {
            text.append(", no commits yet");
        }
        text.append(repo.dirty() ? ", " + repo.changedFiles() + " uncommitted " + (repo.changedFiles() == 1 ? "change" : "changes")
                : ", no uncommitted changes");
        if (repo.upstream() != null && repo.behind() != null) {
            if (repo.behind() > 0) {
                text.append(", ").append(repo.behind()).append(" behind ").append(repo.upstream());
            }
            if (repo.ahead() != null && repo.ahead() > 0) {
                text.append(", ").append(repo.ahead()).append(" ahead of ").append(repo.upstream());
            }
            if (repo.behind() == 0 && (repo.ahead() == null || repo.ahead() == 0)) {
                text.append(", level with ").append(repo.upstream());
            }
        }
        return text.toString();
    }
}
