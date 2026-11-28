package com.triage.agent.bridge.ports.outbound;

import java.util.List;

import reactor.core.publisher.Mono;

/**
 * One kind of thing the person can pick in the prompt box, and what a model is told about the
 * picks. Each slice that has something to pick implements this, so the bridge slice never needs to
 * know what a repository, a cluster or a skill is.
 */
public interface SelectionPort {

    /** Picked for a whole session: folder names of repositories in the workspace. */
    String REPOS = "repos";
    /** Picked for a whole session: kubeconfig context names. */
    String CLUSTERS = "clusters";
    /** Attached to one message: skill ids. */
    String SKILLS = "skills";

    /** Which of the kinds above this port describes. */
    String kind();

    /**
     * What the model should know about these picks, as plain text.
     *
     * @param picks at least one id of this kind
     * @return errors with IllegalArgumentException, in words for the person, when a pick does not exist
     */
    Mono<String> describe(List<String> picks);
}
