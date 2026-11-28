package com.triage.agent.workspace.adapters.inbound;

import java.util.List;

import org.springframework.stereotype.Component;

import com.triage.agent.bridge.ports.outbound.SelectionPort;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Tells a model which repositories the person picked for a session. The page has already brought
 * each one up to date when it was picked; this only reports what is on disk now.
 */
@Component
@RequiredArgsConstructor
public class RepoSelectionAdapter implements SelectionPort {

    private final WorkspaceInboundPort workspace;

    @Override
    public String kind() {
        return REPOS;
    }

    @Override
    public Mono<String> describe(List<String> picks) {
        return workspace.status().map(status -> describe(status, picks));
    }

    static String describe(WorkspaceStatus status, List<String> picks) {
        StringBuilder text = new StringBuilder("""
                The user picked these repositories for this session. Start with them: they are in the workspace \
                folder and were brought up to date when they were picked.
                """);
        for (String pick : picks) {
            Repo repo = status.repos().stream().filter(candidate -> candidate.name().equals(pick)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("The repository " + pick
                            + " is not in the workspace. Add it again, or take it out of the selection."));
            text.append("- ").append(repo.name()).append(": folder ").append(repo.name());
            text.append(repo.branch() == null ? ", no branch checked out" : ", branch " + repo.branch());
            if (repo.commit() != null) {
                text.append(", at commit ").append(repo.commit().length() > 10 ? repo.commit().substring(0, 10) : repo.commit());
                if (repo.subject() != null && !repo.subject().isBlank()) {
                    text.append(" \"").append(shortened(repo.subject())).append('"');
                }
            }
            if (repo.behind() != null && repo.behind() > 0) {
                text.append(", ").append(repo.behind()).append(" commits behind its remote");
            }
            if (repo.dirty()) {
                text.append(", with uncommitted changes in ").append(repo.changedFiles())
                        .append(repo.changedFiles() == 1 ? " file" : " files");
            }
            text.append('\n');
        }
        text.append("""
                To run a command inside one, pass its folder name as cwd. Do not switch their branches unless the \
                user asks. Look at another repository only when the evidence leads there.""");
        return text.toString();
    }

    private static String shortened(String subject) {
        String oneLine = subject.strip().replace('"', '\'');
        return oneLine.length() > 80 ? oneLine.substring(0, 79) + "…" : oneLine;
    }
}
