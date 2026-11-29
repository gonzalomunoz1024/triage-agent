package com.triage.agent.devin.domain;

import java.util.List;

/** Writes the prompt that starts a Devin triage session. */
public final class TriagePrompt {

    static final int MAX_ISSUE_CHARS = 20_000;
    static final int MAX_OBSERVATIONS = 30;

    /** The label of the fenced block Devin uses to ask the person's machine to run commands. */
    public static final String REQUEST_BLOCK = "triage-request";
    /** The last evidence message ends with this when evidence is sent as messages. */
    public static final String END_OF_EVIDENCE = "END OF EVIDENCE";
    /** The heading of the section that says what the person's machine can run. */
    public static final String RELAY_HEADING = "## What the person's machine can run for you";

    /**
     * How Devin asks the person's machine to run something, written from what each kind of command
     * offers. It is in the prompt, not only in the generated playbook, so it also applies when the
     * user brings a playbook of their own.
     */
    static String relay(List<RelayOffer> offers) {
        StringBuilder text = new StringBuilder(RELAY_HEADING).append('\n')
                .append("You work in your own machine. From there you cannot reach what only the person's machine "
                        + "can reach: a cluster, the person's network, their own checkouts. The person's app can run "
                        + "commands on that machine for you and send you what they print. When what you have is not "
                        + "enough, send a message that contains a fenced block labelled ").append(REQUEST_BLOCK)
                .append(" with one command per line, then wait for the answer:\n\n")
                .append("```").append(REQUEST_BLOCK).append('\n');
        offers.forEach(offer -> offer.examples().forEach(example -> text.append(example).append('\n')));
        text.append("```\n\nWhat you can ask for:\n");
        offers.forEach(offer -> text.append("- ").append(offer.rules()).append('\n'));
        text.append("\nFor every request: at most ").append(EvidenceRequest.MAX_COMMANDS)
                .append(" lines in one block, each a whole command on one line. Ask for what you need in one go "
                        + "rather than one command at a time. Some requests wait for the person to approve them, so "
                        + "say in one sentence before the block why you need them. Never ask for passwords, tokens, "
                        + "keys or the contents of secrets; credentials in the output are masked as [redacted] "
                        + "anyway. The output comes back as a message; long output is cut to fit, so ask for a "
                        + "narrow command rather than a long listing. A command that is refused comes back with the "
                        + "reason, so you can ask differently.\n");
        return text.toString();
    }

    /**
     * How Devin shows what it is doing. Its API has no feed of a session's steps: the person's app
     * can only read the session's messages and its structured output, so Devin is asked to keep its
     * plan there while it works.
     */
    public static final String KEEPING_POSTED = """
            ## Keep the person posted
            The person follows this session from their own app. It cannot see your steps: it only reads \
            your messages and your structured output, every few seconds. So keep the progress part of the \
            structured output current while you work (provide_structured_output with is_final false):
            - As soon as you have read the task, put your plan in progress.steps: 3 to 8 short steps in \
            order, each with a status (pending, in_progress, done or skipped), and say in progress.now, in \
            one sentence, what you are doing.
            - Update it each time you start or finish a step.
            - Until you conclude, leave summary and root_cause empty, category unknown, confidence 0 and \
            evidence empty, so that a report of progress is not taken for your answer.
            - If you cannot update the structured output before the end, send a one-line message when you \
            start each step instead.
            """;

    private TriagePrompt() {
    }

    /**
     * The prompt as it was before the person's machine could run more than read-only oc commands:
     * Devin is offered those when the triage has a cluster, and nothing otherwise.
     */
    public static String build(DevinTriageRequest request, List<EvidenceItem> evidence, List<Attachment> attachments,
            List<String> observations, String inlinePlaybook, int evidenceParts) {
        return build(request, evidence, attachments, observations, inlinePlaybook, evidenceParts,
                request.cluster().present() ? List.of(RelayOffer.readOnlyOc()) : List.of());
    }

    /**
     * @param observations   what the app noticed while collecting
     * @param inlinePlaybook playbook text to include when it could not be stored in Devin; null otherwise
     * @param evidenceParts  the number of messages the evidence follows in, when it could not be uploaded;
     *                       0 when it is attached
     * @param offers         what the person's machine can run for Devin in this triage, one entry per kind of
     *                       command; empty when it can run nothing, and Devin is then not told to ask
     */
    public static String build(DevinTriageRequest request, List<EvidenceItem> evidence, List<Attachment> attachments,
            List<String> observations, String inlinePlaybook, int evidenceParts, List<RelayOffer> offers) {
        StringBuilder text = new StringBuilder();
        text.append("Triage this problem seen on OpenShift and fix it if the fix belongs in one of the "
                + "repositories below.\n\n");

        List<String> picturesNotSent = evidence.stream().filter(item -> item.kind() == EvidenceItem.Kind.IMAGE)
                .map(EvidenceItem::name)
                .filter(name -> attachments.stream().noneMatch(attachment -> attachment.name().equals(name)))
                .toList();
        boolean picturesSent = evidence.stream().anyMatch(item -> item.kind() == EvidenceItem.Kind.IMAGE
                && !picturesNotSent.contains(item.name()));

        text.append("## The problem\n");
        String issue = !request.issue().isEmpty() ? request.issue()
                : picturesSent ? "(no description; see the attached screenshots)"
                        : "(no description, and the person's screenshots could not be sent: ask the person what "
                                + "the problem is before you do anything else)";
        text.append(issue.length() > MAX_ISSUE_CHARS ? issue.substring(0, MAX_ISSUE_CHARS) + "\n[cut]" : issue)
                .append("\n\n");

        boolean bundle = attachments.stream().anyMatch(attachment -> attachment.name().equals(EvidenceBundle.NAME));
        ClusterTarget cluster = request.cluster();
        if (cluster.present()) {
            text.append("## Where it shows\n");
            if (cluster.environment() != null) {
                text.append("- environment: ").append(cluster.environment()).append('\n');
            }
            if (cluster.context() != null) {
                text.append("- oc context: ").append(cluster.context()).append('\n');
            }
            text.append("- namespace: ").append(cluster.namespace()).append('\n');
            for (String workload : cluster.workloads()) {
                text.append(ClusterTarget.isSelector(workload) ? "- pods matching: " : "- workload: ")
                        .append(workload).append('\n');
            }
            if (cluster.valuesFile() != null) {
                text.append("- this environment's settings in the deploy repository: ").append(cluster.valuesFile())
                        .append('\n');
            }
            if (cluster.since() != null) {
                text.append("- logs cover the last ").append(cluster.since()).append('\n');
            }
            text.append(bundle || evidenceParts > 0 ? "You cannot reach this cluster. The evidence was collected for you."
                    : "You cannot reach this cluster.").append("\n\n");
        }

        if (observations != null && !observations.isEmpty()) {
            text.append("## What the collecting app noticed\n");
            observations.stream().limit(MAX_OBSERVATIONS).forEach(line -> text.append("- ").append(line).append('\n'));
            text.append("These are observations, not conclusions. Check them against the evidence.\n\n");
        }

        if (!request.repos().isEmpty()) {
            text.append("## Repositories\n");
            for (RepoTarget repo : request.repos()) {
                text.append("- ").append(repo.repo()).append(" (")
                        .append(repo.role() == RepoTarget.Role.DEPLOY ? "deploy repository" : "code repository")
                        .append(", branch ").append(repo.describeBranch()).append("): ");
                List<String> archives = attachments.stream().map(Attachment::name)
                        .filter(name -> RepoArchiveName.belongsTo(repo, name)).toList();
                boolean packaged = evidence.stream().anyMatch(item -> RepoArchiveName.belongsTo(repo, item.name()));
                if (repo.devinHasAccess()) {
                    text.append("clone it as usual.");
                } else if (!archives.isEmpty()) {
                    text.append("you may not have access to it, so its contents are attached as ")
                            .append(String.join(", ", archives))
                            .append(archives.size() > 1 ? " (unzip all parts into one folder)" : "")
                            .append(". Read it from there. If you cannot push to it, put the exact change in the "
                                    + "patch field of your answer as a unified diff instead of opening a pull "
                                    + "request.");
                } else if (packaged && evidenceParts > 0) {
                    text.append("you may not have access to it, so its files follow as text in the evidence "
                            + "messages (as much as fits). If you cannot push to it, put the exact change in the "
                            + "patch field of your answer as a unified diff.");
                } else {
                    text.append("you may not have access to it, and the user's machine could not package it, so it "
                            + "is not attached. Work without it, and say what you would need from it.");
                }
                text.append('\n');
            }
            text.append('\n');
        }

        if (!attachments.isEmpty()) {
            text.append("## Attachments\n");
            for (Attachment attachment : attachments) {
                // a picture this connection took only as a smaller copy is named as Devin has it
                boolean smaller = attachment.sentAs() != null;
                text.append("- ").append(smaller ? attachment.sentAs() : attachment.name()).append(": ")
                        .append(describe(attachment.name(), evidence))
                        .append(smaller ? " (a smaller copy of the person's screenshot; small text may be hard to "
                                + "read, ask if you need a detail)" : "")
                        .append('\n');
            }
            if (attachments.stream().anyMatch(attachment -> attachment.name().equals(EvidenceBundle.NAME))) {
                text.append("Start with MANIFEST.md inside ").append(EvidenceBundle.NAME).append(".\n");
            }
            text.append('\n');
        }
        if (evidenceParts > 0) {
            text.append("## Evidence\n")
                    .append("Files cannot be uploaded on this connection, so the evidence follows as ")
                    .append(evidenceParts).append(evidenceParts == 1 ? " message" : " messages")
                    .append(" right after this prompt. ")
                    .append(evidenceParts == 1 ? "Read it before you conclude: it ends with "
                            : "Read them all before you conclude: the last one ends with ")
                    .append(END_OF_EVIDENCE).append('.')
                    // a message can get lost on the way: Devin must not wait for it forever
                    .append(offers.isEmpty() ? "" : " If one of them has not arrived, do not wait for it: ask for "
                            + "what you still need with a " + REQUEST_BLOCK + " block, as described below.")
                    .append("\n\n");
        }

        if (!bundle && evidenceParts == 0) {
            // a playbook kept in Devin tells it to start with the bundle: say so when there is none
            text.append("## Evidence\n")
                    .append("No cluster evidence comes with this session, so there is no ").append(EvidenceBundle.NAME)
                    .append(" and no MANIFEST.md. Do not look for them, whatever the playbook says. ")
                    .append(offers.isEmpty() ? "Work from the description and the repositories."
                            : cluster.present()
                                    ? "Ask for what you need from the cluster with a " + REQUEST_BLOCK
                                            + " block, as described below."
                                    : "Work from the description and the repositories, and ask for what only the "
                                            + "person's machine can reach with a " + REQUEST_BLOCK
                                            + " block, as described below.")
                    .append("\n\n");
        }
        if (!picturesNotSent.isEmpty()) {
            text.append("## Pictures you do not have\n")
                    .append("The person attached ").append(picturesNotSent.size() == 1 ? "a screenshot ("
                            : picturesNotSent.size() + " screenshots (")
                    .append(String.join(", ", picturesNotSent))
                    .append("), but this connection could not carry ").append(picturesNotSent.size() == 1 ? "it" : "them")
                    .append(". Do not look for ").append(picturesNotSent.size() == 1 ? "it" : "them")
                    .append(". If the description is not enough without ")
                    .append(picturesNotSent.size() == 1 ? "it" : "them")
                    .append(", ask the person to describe what ").append(picturesNotSent.size() == 1 ? "it shows" : "they show")
                    .append(" and wait for the answer.\n\n");
        }

        if (!offers.isEmpty()) {
            text.append(relay(offers)).append('\n');
        }

        if (inlinePlaybook != null) {
            text.append("## How to work (playbook)\n").append(inlinePlaybook.strip()).append("\n\n");
        }

        if (!request.skills().isEmpty()) {
            text.append("## Skills the person attached\n")
                    .append("The person picked these for this problem. Follow them as well as the playbook; where "
                            + "the two differ, the skill wins.\n\n");
            for (Guidance skill : request.skills()) {
                text.append("### ").append(skill.name()).append('\n').append(skill.body()).append("\n\n");
            }
        }

        text.append(KEEPING_POSTED).append('\n');

        text.append("""
                ## When you finish
                Open a pull request only for a change you have checked. Then fill in the structured output: \
                summary, root_cause, category, confidence (0-100, from the evidence), evidence (quoted lines with \
                their file), suspected_files, fix, fix_repo, pull_request_url, patch (only when you could not \
                push), verification and needs_human. If you need something only the person can give that no \
                command on their machine can (access, a decision), ask in a message and wait.""");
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
