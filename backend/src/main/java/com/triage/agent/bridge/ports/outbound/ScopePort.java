package com.triage.agent.bridge.ports.outbound;

import java.util.List;

import reactor.core.publisher.Mono;

/**
 * What a model is told about where the picked repositories run on the picked clusters, so it reads
 * logs from their workloads only. The slice that knows about deployments implements this, so the
 * bridge slice never needs to know what a repository, a cluster or a deployment is.
 */
public interface ScopePort {

    /** Says nothing: for an app without deployments to tell about. */
    ScopePort NONE = (repos, clusters) -> Mono.empty();

    /**
     * What the model should know, as plain text.
     *
     * @param repos    at least one picked repository, by its workspace folder name
     * @param clusters at least one picked kubeconfig context name
     * @return empty when there is nothing to tell
     */
    Mono<String> describe(List<String> repos, List<String> clusters);
}
