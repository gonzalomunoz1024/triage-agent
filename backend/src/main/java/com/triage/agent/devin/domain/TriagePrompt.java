package com.triage.agent.devin.domain;

import java.util.List;

/** Writes the prompt that starts a Devin triage session. */
public final class TriagePrompt {

    static final int MAX_ISSUE_CHARS = 20_000;

    private TriagePrompt() {
    }

    /**
     * @param inlinePlaybook playbook text to include when it could not be stored in Devin; null otherwise
     */
    public static String build(DevinTriageRequest request, List<EvidenceItem> evidence, List<Attachment> attachments,
            String inlinePlaybook) {
        StringBuilder text = new StringBuilder();
        text.append("Triage this problem seen on OpenShift and fix it if the fix belongs in one of the "
                + "repositories below.\n\n");

        text.append("## The problem\n");
        String issue = request.issue().isEmpty() ? "(no description; see the attached screenshots)" : request.issue();
        text.append(issue.length() > MAX_ISSUE_CHARS ? issue.substring(0, MAX_ISSUE_CHARS) + "\n[cut]" : issue)
                .append("\n\n");

        ClusterTarget cluster = request.cluster();
        if (cluster.present()) {
            text.append("## Where it shows\n");
            if (cluster.context() != null) {
                text.append("- oc context: ").append(cluster.context()).append('\n');
            }
            text.append("- namespace: ").append(cluster.namespace()).append('\n');
            if (cluster.workload() != null) {
                text.append(cluster.workloadIsSelector() ? "- pods matching: " : "- deployment: ")
                        .append(cluster.workload()).append('\n');
            }
            if (cluster.since() != null) {
                text.append("- logs cover the last ").append(cluster.since()).append('\n');
            }
            text.append("You cannot reach this cluster. The evidence below was collected for you.\n\n");
        }

        if (!request.repos().isEmpty()) {
            text.append("## Repositories\n");
            for (RepoTarget repo : request.repos()) {
                text.append("- ").append(repo.repo()).append(" (")
                        .append(repo.role() == RepoTarget.Role.DEPLOY ? "deploy repository" : "code repository")
                        .append(", branch ").append(repo.describeBranch()).append("): ");
                if (repo.devinHasAccess()) {
                    text.append("clone it as usual.");
                } else if (attachments.stream().noneMatch(a -> a.name().equals(RepoArchiveName.of(repo)))) {
                    text.append("you may not have access to it, and the user's machine could not package it, so it "
                            + "is not attached. Work without it, and say what you would need from it.");
                } else {
                    text.append("you may not have access to it, so its contents are attached as ")
                            .append(RepoArchiveName.of(repo))
                            .append(". Read it from there. If you cannot push to it, put the exact change in "
                                    + "your answer as a unified diff instead of opening a pull request.");
                }
                text.append('\n');
            }
            text.append('\n');
        }

        if (!attachments.isEmpty()) {
            text.append("## Attachments\n");
            for (Attachment attachment : attachments) {
                text.append("- ").append(attachment.name()).append(": ")
                        .append(describe(attachment.name(), evidence)).append('\n');
            }
            text.append("Start with MANIFEST.md inside ").append(EvidenceBundle.NAME)
                    .append(" when it is attached.\n\n");
        }

        if (inlinePlaybook != null) {
            text.append("## How to work (playbook)\n").append(inlinePlaybook.strip()).append("\n\n");
        }

        text.append("""
                ## When you finish
                Open a pull request only for a change you have checked. Then fill in the structured output: \
                summary, root_cause, category, confidence (0-100, from the evidence), evidence (quoted lines with \
                their file), suspected_files, fix, fix_repo, pull_request_url, verification and needs_human. \
                If you need something only the person can get (another oc command, access), ask in a message and \
                wait.""");
        return text.toString();
    }

    private static String describe(String name, List<EvidenceItem> evidence) {
        if (name.equals(EvidenceBundle.NAME)) {
            long files = evidence.stream().filter(item -> item.kind() == EvidenceItem.Kind.CLUSTER
                    || item.kind() == EvidenceItem.Kind.LOGS || item.kind() == EvidenceItem.Kind.MANIFEST).count();
            return "cluster evidence (" + files + " files: oc output and container logs)";
        }
        return evidence.stream().filter(item -> item.name().equals(name)).findFirst()
                .map(EvidenceItem::description).orElse("attached file");
    }

    /** A short session title from the issue when the user gave none. */
    public static String title(DevinTriageRequest request) {
        if (request.title() != null) {
            return request.title();
        }
        String firstLine = request.issue().lines().map(String::strip).filter(line -> !line.isEmpty()).findFirst()
                .orElse("OpenShift issue");
        String title = "Triage: " + firstLine;
        return title.length() > 100 ? title.substring(0, 97) + "..." : title;
    }
}
