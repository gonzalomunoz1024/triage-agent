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
 * @param autoCollect         when Devin asks for more read-only oc output from the same namespace, run it
 *                            and send it without asking each time
 * @param mode                the Devin mode to start the session in; null for the configured default
 * @param skills              the skills the person attached in the prompt box; Devin is told to follow them
 */
public record DevinTriageRequest(String title, String issue, List<ImageInput> images, List<RepoTarget> repos,
        ClusterTarget cluster, PlaybookChoice playbook, Integer maxAcuLimit, boolean reviewBeforeSending,
        boolean autoCollect, String mode, List<Guidance> skills) {

    /** As many skills as one message to an agent in VS Code takes. */
    public static final int MAX_SKILLS = 5;

    public DevinTriageRequest {
        title = title == null || title.isBlank() ? null : title.trim();
        issue = issue == null ? "" : issue.strip();
        images = images == null ? List.of() : List.copyOf(images);
        repos = repos == null ? List.of() : repos.stream().filter(repo -> !repo.repo().isEmpty()).toList();
        cluster = cluster == null ? ClusterTarget.none() : cluster;
        playbook = playbook == null ? PlaybookChoice.generate() : playbook;
        mode = mode == null || mode.isBlank() ? null : mode.trim();
        skills = skills == null ? List.of()
                : skills.stream().filter(skill -> skill != null && !skill.body().isEmpty()).limit(MAX_SKILLS).toList();
    }

    public static DevinTriageRequest of(String title, String issue, List<ImageInput> images, List<RepoTarget> repos,
            ClusterTarget cluster, PlaybookChoice playbook, Integer maxAcuLimit, boolean reviewBeforeSending) {
        return new DevinTriageRequest(title, issue, images, repos, cluster, playbook, maxAcuLimit,
                reviewBeforeSending, false, null, List.of());
    }

    /** The same request without image data, which is kept as evidence files instead. */
    public DevinTriageRequest withoutImageData() {
        return new DevinTriageRequest(title, issue,
                images.stream().map(image -> new ImageInput(image.name(), null)).toList(),
                repos, cluster, playbook, maxAcuLimit, reviewBeforeSending, autoCollect, mode, skills);
    }

    /** The same request, for these repositories and this place on the cluster. */
    public DevinTriageRequest withScope(List<RepoTarget> scopedRepos, ClusterTarget scopedCluster) {
        return new DevinTriageRequest(title, issue, images, scopedRepos, scopedCluster, playbook, maxAcuLimit,
                reviewBeforeSending, autoCollect, mode, skills);
    }

    public DevinTriageRequest withReview() {
        return new DevinTriageRequest(title, issue, images, repos, cluster, playbook, maxAcuLimit, true, autoCollect,
                mode, skills);
    }
}
