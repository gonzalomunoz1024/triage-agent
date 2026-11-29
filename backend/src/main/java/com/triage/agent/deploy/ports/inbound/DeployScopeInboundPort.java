package com.triage.agent.deploy.ports.inbound;

import java.nio.file.Path;
import java.util.List;

import com.triage.agent.deploy.domain.DeployEnvironment;
import com.triage.agent.deploy.domain.DeployScope;

import reactor.core.publisher.Mono;

/**
 * Works out, from the deploy (CD) repositories, which workloads on a cluster belong to the
 * repositories of a triage. Every agent path asks this one place, so logs are scoped the same way
 * whether the app collects them (Devin) or the model asks for them (agents in VS Code).
 */
public interface DeployScopeInboundPort {

    /**
     * What to look for.
     *
     * @param repos      the repositories of the triage: workspace folder names, {@code owner/name}, or folders.
     *                   A code (CI) repository {@code X} stands for its deploy repository {@code X-cd}
     * @param namespace  the namespace asked about; null to take every release on the cluster
     * @param context    the oc context, whose API server picks the releases for that cluster; null for the
     *                   current context
     * @param valuesFile a release the person picked, for example {@code k8s-cd/releases/test/uat/east/values.yaml};
     *                   null to find it from the namespace and cluster
     */
    record Query(List<String> repos, String namespace, String context, String valuesFile) {

        public Query {
            repos = repos == null ? List.of() : List.copyOf(repos);
            namespace = blankToNull(namespace);
            context = blankToNull(context);
            valuesFile = blankToNull(valuesFile);
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value.strip();
        }
    }

    /**
     * Finds each deploy repository in the workspace, cloning a missing one next to its code
     * repository and bringing an existing one up to date, then reads which workloads its matching
     * releases deploy. Never fails: what could not be worked out is in {@link DeployScope#notes()}.
     */
    Mono<DeployScope> scope(Query query);

    /** The releases of a deploy repository checkout, read from its values files. */
    List<DeployEnvironment> releases(Path checkout);
}
