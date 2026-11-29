package com.triage.agent.deploy.application;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.deploy.domain.DeployEnvironment;
import com.triage.agent.deploy.domain.DeployScope;
import com.triage.agent.deploy.ports.inbound.DeployScopeInboundPort;
import com.triage.agent.deploy.ports.outbound.HelmPort;
import com.triage.agent.workspace.domain.Repo;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Follows the firm's convention that each component has a code repository {@code App-<id>-<name>}
 * and a deploy repository {@code App-<id>-<name>-cd} beside it. For each repository of a triage
 * the deploy repository is found in the workspace (cloned from the same server when missing, and
 * always brought up to date), its releases for the namespace and cluster are picked, and the
 * workloads its chart makes for them are read.
 */
@Slf4j
@Service
public class DeployScopeUseCase implements DeployScopeInboundPort {

    static final String DEPLOY_SUFFIX = "-cd";
    static final int MAX_REPOS = 10;

    private final WorkspaceInboundPort workspace;
    private final ClusterInboundPort clusters;
    private final WorkloadFinder finder;

    public DeployScopeUseCase(WorkspaceInboundPort workspace, ClusterInboundPort clusters, HelmPort helm) {
        this.workspace = workspace;
        this.clusters = clusters;
        this.finder = new WorkloadFinder(helm);
    }

    @Override
    public List<DeployEnvironment> releases(Path checkout) {
        return ReleaseScanner.scan(checkout);
    }

    @Override
    public Mono<DeployScope> scope(Query query) {
        if (query.repos().isEmpty()) {
            return Mono.just(DeployScope.empty("No repository was picked, so there is no deploy repository to read "
                    + "the deployment names from."));
        }
        return Mono.zip(workspace.status(), server(query.context()))
                .flatMap(both -> {
                    WorkspaceStatus status = both.getT1();
                    String server = both.getT2().orElse(null);
                    Map<String, String> wanted = deployNames(query.repos());
                    List<String> notes = new ArrayList<>();
                    return Flux.fromIterable(wanted.entrySet())
                            .concatMap(entry -> deployRepo(status, entry.getKey(), entry.getValue(), notes))
                            .collectList()
                            .publishOn(Schedulers.boundedElastic())
                            .map(repos -> read(repos, query, server, notes));
                })
                .onErrorResume(error -> {
                    log.warn("could not work out the deployments: {}", error.toString());
                    return Mono.just(DeployScope.empty("The deployments could not be worked out: "
                            + error.getMessage()));
                });
    }

    /** The deploy repository of each repository, by folder name, with the code repository it is for. */
    static Map<String, String> deployNames(List<String> repos) {
        Map<String, String> names = new LinkedHashMap<>();
        for (String reference : repos) {
            String name = shortName(reference);
            if (name.isEmpty()) {
                continue;
            }
            if (name.toLowerCase(Locale.ROOT).endsWith(DEPLOY_SUFFIX)) {
                names.putIfAbsent(name, null);
            } else {
                names.putIfAbsent(name + DEPLOY_SUFFIX, reference);
            }
            if (names.size() >= MAX_REPOS) {
                break;
            }
        }
        return names;
    }

    /** The release name of a component: {@code App-123-studio-bff-cd} is {@code studio-bff}. */
    static String component(String deployRepo) {
        String name = deployRepo.replaceFirst("(?i)" + DEPLOY_SUFFIX + "$", "");
        String stripped = name.replaceFirst("(?i)^app-[A-Za-z0-9]+-", "");
        return (stripped.isEmpty() ? name : stripped).toLowerCase(Locale.ROOT);
    }

    private static String shortName(String reference) {
        String trimmed = reference == null ? "" : reference.strip().replaceAll("[/\\\\]+$", "").replaceFirst("\\.git$", "");
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf(':'));
        return trimmed.substring(slash + 1);
    }

    /**
     * Brings the deploy repository up to date in the workspace, or clones it from the server its
     * code repository came from. Empty, with a note, when neither works.
     */
    private Mono<DeployScope.DeployRepo> deployRepo(WorkspaceStatus status, String name, String forRepo,
            List<String> notes) {
        Optional<Repo> present = find(status, name);
        String reference = present.map(Repo::name).orElseGet(() -> cloneReference(status, name, forRepo));
        if (reference == null) {
            notes.add("The deploy repository " + name + " is not in the workspace and the app does not know where "
                    + "to clone it from. Add it from the Repositories button.");
            return Mono.empty();
        }
        return workspace.use(reference, null, true)
                .map(result -> result.repo())
                .map(repo -> new DeployScope.DeployRepo(repo.name(), repo.path(), repo.origin(), forRepo))
                .onErrorResume(error -> {
                    if (present.isPresent()) {
                        // a pull that fails still leaves the copy that is here
                        Repo repo = present.get();
                        notes.add("Could not bring " + name + " up to date (" + error.getMessage() + "); read the "
                                + "copy in the workspace.");
                        return Mono.just(new DeployScope.DeployRepo(repo.name(), repo.path(), repo.origin(), forRepo));
                    }
                    notes.add("Could not fetch the deploy repository " + name
                            + (forRepo == null ? "" : " for " + shortName(forRepo)) + ": " + error.getMessage());
                    return Mono.empty();
                });
    }

    private static Optional<Repo> find(WorkspaceStatus status, String name) {
        return status.repos() == null ? Optional.empty()
                : status.repos().stream().filter(repo -> repo.name().equalsIgnoreCase(name)).findFirst();
    }

    /**
     * Where to clone a missing deploy repository from: next to its code repository on the same
     * server, else {@code owner/name} when the code repository was named that way.
     */
    static String cloneReference(WorkspaceStatus status, String name, String forRepo) {
        if (forRepo == null) {
            return null;
        }
        Optional<Repo> code = find(status, shortName(forRepo));
        if (code.isPresent() && code.get().origin() != null) {
            String origin = code.get().origin();
            String codeName = shortName(origin);
            int at = origin.lastIndexOf(codeName);
            if (at > 0) {
                return origin.substring(0, at) + name + origin.substring(at + codeName.length());
            }
        }
        String trimmed = forRepo.strip();
        if (trimmed.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") && !trimmed.startsWith("local/")) {
            return trimmed.substring(0, trimmed.indexOf('/') + 1) + name;
        }
        return null;
    }

    /** The API server of the context, or of the current one when none is named. */
    private Mono<Optional<String>> server(String context) {
        return clusters.status(false)
                .map(status -> pick(status, context).map(ClusterContext::server))
                .onErrorReturn(Optional.empty());
    }

    private static Optional<ClusterContext> pick(ClusterStatus status, String context) {
        return status.contexts().stream()
                .filter(candidate -> context == null ? candidate.current() : candidate.name().equals(context))
                .findFirst();
    }

    private DeployScope read(List<DeployScope.DeployRepo> repos, Query query, String server, List<String> notes) {
        List<DeployScope.Release> releases = new ArrayList<>();
        for (DeployScope.DeployRepo repo : repos) {
            Path checkout = Path.of(repo.path());
            if (!Files.isDirectory(checkout)) {
                continue;
            }
            List<DeployEnvironment> matching = matching(ReleaseScanner.scan(checkout), query, server);
            if (matching.isEmpty()) {
                notes.add(noRelease(repo.name(), query, server));
                continue;
            }
            for (DeployEnvironment environment : matching) {
                WorkloadFinder.Found found = finder.find(checkout, environment.valuesFile(), component(repo.name()));
                if (found.workloads().isEmpty()) {
                    notes.add("No deployment name could be read from " + repo.name() + " for " + environment.label()
                            + ": " + found.how() + ".");
                }
                releases.add(new DeployScope.Release(repo.name(), environment.valuesFile(), environment.namespace(),
                        environment.clusterUrl(), found.workloads(), found.how()));
            }
        }
        return new DeployScope(releases, repos, notes);
    }

    /**
     * The releases for the query: the one picked, else those that deploy to the namespace (on the
     * cluster, when both the context and the values file say which), else, with no namespace, every
     * release on the cluster.
     */
    static List<DeployEnvironment> matching(List<DeployEnvironment> all, Query query, String server) {
        if (query.valuesFile() != null) {
            return all.stream().filter(environment -> environment.valuesFile().equals(query.valuesFile())).toList();
        }
        if (query.namespace() == null && server == null) {
            return List.of();
        }
        return all.stream()
                .filter(environment -> query.namespace() == null || query.namespace().equals(environment.namespace()))
                .filter(environment -> onCluster(environment, server, query.namespace() != null))
                .toList();
    }

    /**
     * @param lenient a release that does not name its cluster still counts, as the namespace already matched
     */
    static boolean onCluster(DeployEnvironment environment, String server, boolean lenient) {
        if (server == null || environment.clusterUrl() == null) {
            return lenient && environment.namespace() != null;
        }
        return server.toLowerCase(Locale.ROOT).contains("//api." + environment.clusterUrl().toLowerCase(Locale.ROOT));
    }

    private static String noRelease(String repo, Query query, String server) {
        if (query.valuesFile() != null) {
            return repo + " has no release " + query.valuesFile() + ".";
        }
        if (query.namespace() != null) {
            return "No release in " + repo + " deploys to namespace " + query.namespace()
                    + (server == null ? "" : " on this cluster") + ".";
        }
        return "No release in " + repo + " deploys to this cluster.";
    }
}
