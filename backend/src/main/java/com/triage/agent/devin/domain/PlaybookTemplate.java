package com.triage.agent.devin.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Writes a Devin playbook for triaging a given set of repositories, following Devin's playbook
 * layout (overview, what is needed, procedure, specifications, advice, forbidden actions). It is
 * the Devin counterpart of the instructions the app gives Copilot: the app knows how this kind of
 * service is built and deployed, so the user does not have to write it down every time.
 */
public final class PlaybookTemplate {

    /** Bump when the text changes, so a stored playbook from an older text is not reused. */
    static final String VERSION = "2";

    private PlaybookTemplate() {
    }

    public static String title(List<RepoTarget> repos) {
        String names = sorted(repos).stream().map(RepoTarget::shortName).distinct().reduce((a, b) -> a + ", " + b)
                .orElse("service");
        String title = "Triage OpenShift issue: " + names;
        return title.length() > 120 ? title.substring(0, 117) + "..." : title;
    }

    /**
     * A key that is the same for the same repositories and roles, so a generated playbook can be
     * reused across triages. The body is part of the key, so an edited text gets its own playbook.
     */
    public static String key(List<RepoTarget> repos, String body) {
        StringBuilder text = new StringBuilder(VERSION).append('\n');
        sorted(repos).forEach(repo -> text.append(repo.repo().toLowerCase()).append(':').append(repo.role())
                .append('\n'));
        text.append(body);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A macro Devin users can type ({@code !triage_ab12cd}); letters, digits, _ and - only. */
    public static String macro(String key) {
        return "!triage_" + key.substring(0, 8);
    }

    public static String body(List<RepoTarget> repos) {
        List<RepoTarget> code = sorted(repos).stream().filter(repo -> repo.role() == RepoTarget.Role.CODE).toList();
        List<RepoTarget> deploy = sorted(repos).stream().filter(repo -> repo.role() == RepoTarget.Role.DEPLOY)
                .toList();

        StringBuilder text = new StringBuilder();
        text.append("""
                ## Overview
                Find the root cause of a problem seen on OpenShift and, when the fix is a change to one of the \
                repositories below, make that change and open a pull request. You cannot reach the cluster: the \
                person who started this session collected the cluster evidence on their machine and attached it.

                ## Repositories
                """);
        if (code.isEmpty() && deploy.isEmpty()) {
            text.append("- (none named; work from the attachments)\n");
        }
        for (RepoTarget repo : code) {
            text.append("- ").append(repo.repo()).append(" (code: source, build, tests, image)\n");
        }
        for (RepoTarget repo : deploy) {
            text.append("- ").append(repo.repo())
                    .append(" (deploy: Helm chart and per-environment values used at deploy time)\n");
        }
        text.append("""

                ## What's Needed From User
                - A description of the problem (in the session prompt).
                - The evidence: oc output (pods, events, describe, rollout history, config maps) and container \
                logs, attached as a bundle with a MANIFEST.md that says what each file is and which command \
                produced it, or sent as messages when files cannot be uploaded.
                - For any repository you cannot clone, its contents are attached as a zip instead.

                ## Procedure
                1. Read MANIFEST.md first, then the logs and events it points to. Note the time the problem starts \
                and the first error, not the last.
                2. Decide where the fault most likely lives:
                   - The image is fine but behaviour differs between environments: look in the deploy repository \
                first (environment variables, probes, resources, routes, mTLS and policy settings, HPA, secret \
                references).
                   - It fails the same way everywhere, or the stack trace points into application code: look in \
                the code repository.
                   - Neither (node, network, quota, an external system down): say so; do not change either \
                repository.
                3. In the deploy repository, the chart is under k8s-cd/charts and the environment overrides under \
                k8s-cd/releases/<envGroup>/<env>/<infra>/values.yaml. Render what was deployed with \
                `helm template <name> ./k8s-cd/charts -f <that values.yaml>` and compare it with the describe \
                output in the evidence.
                4. Confirm the cause against the evidence: quote the log lines, events or file lines that prove it. \
                If the evidence is not enough, ask the person's machine for exactly the output you need in a \
                triage-request block (the session prompt shows the format and what can be asked for), then wait \
                for the answer. Do not guess.
                5. Make the smallest change that fixes the cause, on a new branch from the branch named in the \
                prompt. Run the repository's own build and tests (Gradle or npm). For a deploy repository, render \
                the chart for the affected environment and check the result.
                6. Open a pull request against the named branch. The description gives the root cause, the \
                evidence, the change and how you checked it. For a repository you only have as an attached \
                archive, put the change in the patch field of the structured output as a unified diff instead.
                7. End with the structured output the session asks for.

                ## Specifications
                - The structured output is filled in, with a confidence from 0 to 100 based on the evidence.
                - At most one pull request per repository, against the branch named in the prompt.

                ## Advice and Pointers
                - Logs are already redacted: a value shown as [redacted] was a secret; do not ask for it.
                - Each container has its own log file. A container that restarted also has a log of its previous \
                run; the crash is usually there. An exit reason of OOMKilled means memory, not code.
                - A value masked in an attached repository file is still set in the real file; never write \
                [redacted] into a change.
                - Dependencies resolve through the company's Artifactory, as configured in each repository.

                ## Forbidden Actions
                - Do not try to connect to the cluster, and do not ask for cluster credentials or tokens.
                - Do not put secret values in code, values files, commits or pull requests.
                - Do not change production values unless the evidence shows the problem is there and the prompt \
                names that environment.
                - Do not merge pull requests.
                """);
        return text.toString().strip();
    }

    private static List<RepoTarget> sorted(List<RepoTarget> repos) {
        return repos.stream().sorted(Comparator.comparing((RepoTarget repo) -> repo.repo().toLowerCase())
                .thenComparing(RepoTarget::role)).toList();
    }
}
