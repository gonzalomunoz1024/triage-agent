package com.triage.agent.devin.domain;

import java.util.List;

/**
 * What the user asks for when they start a triage with Devin.
 *
 * @param title               optional session title; one is made from the issue when blank
 * @param issue               what is wrong, in the user's words
 * @param images              screenshots of the problem
 * @param repos               the repositories involved, code and deploy
 * @param cluster             where the problem shows on OpenShift; may be absent
 * @param playbook            how the session is guided
 * @param maxAcuLimit         spending cap for this session; null for the configured default
 * @param reviewBeforeSending stop after gathering evidence so the user can look at it before anything
 *                            leaves this Mac
 */
public record DevinTriageRequest(String title, String issue, List<ImageInput> images, List<RepoTarget> repos,
        ClusterTarget cluster, PlaybookChoice playbook, Integer maxAcuLimit, boolean reviewBeforeSending) {

    public DevinTriageRequest {
        title = title == null || title.isBlank() ? null : title.trim();
        issue = issue == null ? "" : issue.strip();
        images = images == null ? List.of() : List.copyOf(images);
        repos = repos == null ? List.of() : repos.stream().filter(repo -> !repo.repo().isEmpty()).toList();
        cluster = cluster == null ? new ClusterTarget(null, null, null, null) : cluster;
        playbook = playbook == null ? PlaybookChoice.generate() : playbook;
    }

    /** The same request without image data, which is kept as evidence files instead. */
    public DevinTriageRequest withoutImageData() {
        return new DevinTriageRequest(title, issue,
                images.stream().map(image -> new ImageInput(image.name(), null)).toList(),
                repos, cluster, playbook, maxAcuLimit, reviewBeforeSending);
    }
}
