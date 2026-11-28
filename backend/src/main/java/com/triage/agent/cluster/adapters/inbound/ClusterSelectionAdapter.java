package com.triage.agent.cluster.adapters.inbound;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.triage.agent.bridge.ports.outbound.SelectionPort;
import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Tells a model which clusters the person picked for a session, as the context names
 * {@code run_oc} takes. API URLs are left out, as they are everywhere a model is told about
 * clusters.
 */
@Component
@RequiredArgsConstructor
public class ClusterSelectionAdapter implements SelectionPort {

    private final ClusterInboundPort clusters;

    @Override
    public String kind() {
        return CLUSTERS;
    }

    @Override
    public Mono<String> describe(List<String> picks) {
        // without the login check: the page did that when the cluster was picked, and it is slow
        return clusters.status(false).map(status -> describe(status, picks));
    }

    static String describe(ClusterStatus status, List<String> picks) {
        StringBuilder text = new StringBuilder("""
                The user picked these clusters for this session. Look at these and no others, and pass --context \
                on every run_oc call:
                """);
        for (String pick : picks) {
            ClusterContext context = status.contexts().stream().filter(candidate -> candidate.name().equals(pick))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("There is no cluster login named "
                            + pick + " any more. Check the clusters again, or take it out of the selection."));
            // every project the user has a context for on the same cluster
            Set<String> projects = new LinkedHashSet<>();
            if (context.namespace() != null) {
                projects.add(context.namespace());
            }
            status.contexts().stream()
                    .filter(other -> context.server() != null && context.server().equals(other.server()))
                    .map(ClusterContext::namespace).filter(Objects::nonNull).forEach(projects::add);
            text.append("- --context ").append(context.name());
            if (!projects.isEmpty()) {
                text.append(" (projects the user has used there: ").append(String.join(", ", projects)).append(')');
            }
            text.append('\n');
        }
        text.append("""
                When the user has not named a project, start with the first one listed for the cluster, and ask \
                which one they mean only if nothing there matches the problem.""");
        return text.toString();
    }
}
