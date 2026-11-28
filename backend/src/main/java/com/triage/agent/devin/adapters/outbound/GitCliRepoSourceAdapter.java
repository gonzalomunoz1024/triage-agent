package com.triage.agent.devin.adapters.outbound;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import com.triage.agent.devin.config.DevinProperties;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.devin.ports.outbound.RepoSourcePort;
import com.triage.agent.shared.OutputRedactor;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.RepoRef;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;
import com.triage.agent.workspace.ports.outbound.GitCliPort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Fetches a repository with the {@code git} on this Mac, using whatever credentials git already
 * has (Keychain credential helper, SSH agent, gh auth). The app never asks for or stores a GitHub
 * token, and git never prompts: if credentials are missing the clone fails with git's own message.
 *
 * <p>It is always a fresh, shallow clone of one branch into the triage's own folder. The
 * repository workspace is only asked where to clone from: when the workspace already holds the
 * repository, the same address is used, since git is known to be able to reach it. The workspace's
 * own checkout is never switched or changed, because Copilot may be working in it.
 */
@Slf4j
@Component
public class GitCliRepoSourceAdapter implements RepoSourcePort {

    private final DevinProperties properties;
    private final GitCliPort git;
    private final WorkspaceInboundPort workspace;

    public GitCliRepoSourceAdapter(DevinProperties properties, GitCliPort git, WorkspaceInboundPort workspace) {
        this.properties = properties;
        this.git = git;
        this.workspace = workspace;
    }

    @Override
    public Mono<Path> checkout(RepoTarget repo, Path workDir) {
        if (repo.localPath() != null) {
            return Mono.fromCallable(() -> localFolder(repo.localPath()));
        }
        return workspace.status().flatMap(status -> {
            String url = cloneUrl(repo, status);
            String shown = RepoRef.withoutCredentials(url);
            Path target = workDir.resolve(repo.shortName().replaceAll("[^A-Za-z0-9._-]", "_"));
            List<String> args = new ArrayList<>(List.of("clone", "--depth", "1", "--single-branch", "--no-tags"));
            if (repo.branch() != null) {
                args.addAll(List.of("--branch", repo.branch()));
            }
            args.addAll(List.of("--", url, target.toString()));
            return git.run(null, args, properties.git().timeout()).map(output -> {
                if (output.succeeded()) {
                    return target;
                }
                String message = OutputRedactor.redact((output.stderr() + "\n" + output.stdout()).strip());
                log.info("git clone of {} failed: {}", repo.repo(), message);
                throw new IllegalStateException(output.timedOut()
                        ? "git clone of " + repo.repo() + " took longer than " + properties.git().timeout().toSeconds()
                                + " seconds."
                        : "git could not fetch " + repo.repo() + " from " + shown + ": " + lastLines(message)
                                + " Check that git on this Mac can clone it (in Terminal: git clone " + shown + ").");
            });
        }).onErrorMap(java.io.IOException.class, error -> new IllegalStateException(
                "git was not found on this Mac, so " + repo.repo() + " cannot be fetched.", error));
    }

    /**
     * Where {@code owner/name} is cloned from: the address the workspace already uses for it, else
     * the configured base, else the base the workspace uses for everything.
     */
    String cloneUrl(RepoTarget repo, WorkspaceStatus status) {
        for (Repo known : status.repos() == null ? List.<Repo>of() : status.repos()) {
            RepoRef origin = RepoRef.ofOrigin(known.origin());
            if (origin != null && origin.path() != null && origin.path().equalsIgnoreCase(repo.repo())) {
                return known.origin();
            }
        }
        String base = properties.git().baseUrl();
        if (base == null) {
            return RepoRef.parse(repo.repo(), status.gitBase()).cloneUrl();
        }
        // git@host and git@host:prefix join with a colon; everything else is a URL
        if (!base.contains("://") && base.contains("@")) {
            return (base.contains(":") ? (base.endsWith(":") ? base : base + "/") : base + ":") + repo.repo() + ".git";
        }
        return base + "/" + repo.repo() + ".git";
    }

    /** A folder the user named: a path, or the name of a repository in the workspace. */
    private Path localFolder(String named) {
        Path local = Path.of(named.replaceFirst("^~", System.getProperty("user.home")));
        if (!local.isAbsolute() && !Files.isDirectory(local)) {
            local = workspace.directory().resolve(named);
        }
        if (!Files.isDirectory(local)) {
            throw new IllegalStateException("The folder " + named + " does not exist.");
        }
        return local;
    }

    private static String lastLines(String text) {
        List<String> lines = text.lines().filter(line -> !line.isBlank()).toList();
        return String.join(" ", lines.subList(Math.max(0, lines.size() - 2), lines.size()));
    }
}
