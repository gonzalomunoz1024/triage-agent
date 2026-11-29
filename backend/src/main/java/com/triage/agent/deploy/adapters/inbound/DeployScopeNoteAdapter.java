package com.triage.agent.deploy.adapters.inbound;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

import com.triage.agent.bridge.ports.outbound.ScopePort;
import com.triage.agent.deploy.domain.DeployScope;
import com.triage.agent.deploy.ports.inbound.DeployScopeInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Tells a model, for each picked cluster, which workloads the picked repositories deploy there, as
 * their deploy (CD) repositories say, and to read logs from those workloads' pods only. A namespace
 * is often shared with other teams, whose pods are none of the model's business.
 */
@Component
@RequiredArgsConstructor
public class DeployScopeNoteAdapter implements ScopePort {

    /** A session asks on every message; the deploy repositories are not fetched again within this time. */
    static final Duration REUSE = Duration.ofMinutes(5);

    private final DeployScopeInboundPort deploys;
    private final Map<List<String>, Map.Entry<Instant, DeployScope>> recent =
            new ConcurrentHashMap<>();

    @Override
    public Mono<String> describe(List<String> repos, List<String> clusters) {
        // one cluster after the other: each may bring the same deploy repository up to date
        return Flux.fromIterable(clusters)
                .concatMap(context -> scope(repos, context).map(scope -> Map.entry(context, scope)))
                .collectList()
                .map(DeployScopeNoteAdapter::describe);
    }

    private Mono<DeployScope> scope(List<String> repos, String context) {
        List<String> key = new ArrayList<>(repos);
        key.add("@" + context);
        Map.Entry<Instant, DeployScope> known = recent.get(key);
        if (known != null && known.getKey().plus(REUSE).isAfter(Instant.now())) {
            return Mono.just(known.getValue());
        }
        return deploys.scope(new DeployScopeInboundPort.Query(repos, null, context, null))
                .doOnNext(scope -> {
                    if (recent.size() > 50) {
                        recent.clear();
                    }
                    recent.put(List.copyOf(key), Map.entry(Instant.now(), scope));
                });
    }

    static String describe(List<Map.Entry<String, DeployScope>> scopes) {
        StringBuilder text = new StringBuilder();
        Set<String> notes = new LinkedHashSet<>();
        boolean found = false;
        for (Map.Entry<String, DeployScope> entry : scopes) {
            DeployScope scope = entry.getValue();
            List<DeployScope.Release> releases = scope.releases().stream()
                    .filter(release -> !release.workloads().isEmpty()).toList();
            if (releases.isEmpty()) {
                text.append("On --context ").append(entry.getKey())
                        .append(", no deployments of the picked repositories were found.\n");
                notes.addAll(scope.notes());
                continue;
            }
            found = true;
            text.append("On --context ").append(entry.getKey()).append(", the picked repositories are deployed as:\n");
            for (DeployScope.Release release : releases) {
                text.append("- namespace ").append(release.namespace() == null ? "(not said)" : release.namespace())
                        .append(": ").append(String.join(", ", release.workloads()))
                        .append(" (from ").append(release.repo()).append(", ").append(release.valuesFile()).append(")\n");
            }
        }
        if (found) {
            text.append("""
                    Read logs only from the pods of these workloads: find them with oc get pods -l <the selector \
                    of the deployment> or read them with oc logs deployment/<name>. Never read the logs of other pods \
                    in the namespace unless the user names them. If a deployment you need is not listed, ask the \
                    user.""");
        } else {
            text.append("""
                    So the app cannot say which pods are the user's. Tell the user, and ask which deployments to \
                    look at before reading any logs.""");
        }
        if (!notes.isEmpty()) {
            text.append("\nWhy: ").append(String.join(" ", notes));
        }
        return text.toString();
    }
}
