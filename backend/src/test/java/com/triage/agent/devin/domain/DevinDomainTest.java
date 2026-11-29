package com.triage.agent.devin.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.devin.config.DevinProperties;

import org.junit.jupiter.api.Test;

class DevinDomainTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static DevinSession session(String status, String detail) {
        return new DevinSession("devin-1", "u", null, status, detail, 0, null, null);
    }

    private static DevinSession session(String status, String detail, JsonNode output) {
        return new DevinSession("devin-1", "u", null, status, detail, 0, null, output);
    }

    private static DevinSession answered(String status, String detail) {
        JsonNode output = MAPPER.createObjectNode().put("root_cause", "PRICING_URL points at the wrong port");
        return new DevinSession("devin-1", "u", null, status, detail, 0, null, output);
    }

    private static TriageStage stage(DevinSession session, TriageStage current, boolean pending) {
        return SessionStage.of(session, current, pending).stage();
    }

    @Test
    void mapsDevinStatusesToStages() {
        assertThat(stage(session("new", null), TriageStage.STARTING, false)).isEqualTo(TriageStage.STARTING);
        assertThat(stage(session("running", "working"), TriageStage.STARTING, false)).isEqualTo(TriageStage.RUNNING);
        assertThat(stage(session("running", "waiting_for_user"), TriageStage.RUNNING, false))
                .isEqualTo(TriageStage.NEEDS_YOU);
        assertThat(stage(session("running", "finished"), TriageStage.RUNNING, false)).isEqualTo(TriageStage.DONE);
        assertThat(stage(session("exit", null), TriageStage.RUNNING, false)).isEqualTo(TriageStage.DONE);
        assertThat(stage(session("error", "error"), TriageStage.RUNNING, false)).isEqualTo(TriageStage.FAILED);
        assertThat(SessionStage.of(session("suspended", "out_of_credits"), TriageStage.RUNNING, false).note())
                .contains("no capacity");
        // a finished session that later sleeps is still finished
        assertThat(stage(session("suspended", "inactivity"), TriageStage.DONE, false)).isEqualTo(TriageStage.DONE);
        assertThat(stage(session("suspended", "inactivity"), TriageStage.RUNNING, false))
                .isEqualTo(TriageStage.SUSPENDED);
    }

    @Test
    void anAnswerCountsEvenWhenDevinOnlySaysItIsWaiting() {
        // Devin often ends in "waiting for user" or goes to sleep with the answer filled in
        assertThat(stage(answered("running", "waiting_for_user"), TriageStage.RUNNING, false))
                .isEqualTo(TriageStage.DONE);
        assertThat(stage(answered("suspended", "inactivity"), TriageStage.RUNNING, false)).isEqualTo(TriageStage.DONE);
        // an answer does not hide a limit that stopped the session
        assertThat(stage(answered("suspended", "out_of_credits"), TriageStage.RUNNING, false))
                .isEqualTo(TriageStage.SUSPENDED);
        // the empty shape of an answer is not an answer
        JsonNode empty = MAPPER.createObjectNode().put("root_cause", " ").putNull("summary");
        assertThat(SessionStage.answered(new DevinSession("d", "u", null, "running", "working", 0, null, empty)))
                .isFalse();
    }

    @Test
    void aRequestForMoreEvidenceNeedsTheUserWhateverDevinSays() {
        assertThat(stage(session("running", "working"), TriageStage.RUNNING, true)).isEqualTo(TriageStage.NEEDS_YOU);
        assertThat(stage(answered("running", "waiting_for_user"), TriageStage.RUNNING, true))
                .isEqualTo(TriageStage.NEEDS_YOU);
        assertThat(SessionStage.of(session("running", "waiting_for_user"), TriageStage.RUNNING, true).note())
                .contains("Approve or decline");
        // but not once the session is over
        assertThat(stage(session("exit", null), TriageStage.RUNNING, true)).isEqualTo(TriageStage.DONE);
    }

    @Test
    void thePlaybookKeyDependsOnReposAndTextNotOnOrder() {
        RepoTarget code = new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null);
        RepoTarget cd = new RepoTarget("acme/checkout-cd", null, RepoTarget.Role.DEPLOY, false, null);
        String body = PlaybookTemplate.body(List.of(code, cd));

        assertThat(PlaybookTemplate.key(List.of(code, cd), body)).isEqualTo(PlaybookTemplate.key(List.of(cd, code), body));
        assertThat(PlaybookTemplate.key(List.of(code), body)).isNotEqualTo(PlaybookTemplate.key(List.of(code, cd), body));
        assertThat(PlaybookTemplate.key(List.of(code, cd), body + "!"))
                .isNotEqualTo(PlaybookTemplate.key(List.of(code, cd), body));
        assertThat(PlaybookTemplate.macro(PlaybookTemplate.key(List.of(code), body))).matches("![A-Za-z0-9_-]+");
        assertThat(body).contains("acme/checkout-cd (deploy", "Forbidden Actions", "helm template",
                TriagePrompt.REQUEST_BLOCK, "patch");
    }

    @Test
    void thePromptSaysHowEachRepositoryReachesDevin() {
        RepoTarget cd = new RepoTarget("acme/checkout-cd", "release", RepoTarget.Role.DEPLOY, false, null);
        DevinTriageRequest request = DevinTriageRequest.of(null, "Pods crash", List.of(), List.of(cd),
                new ClusterTarget("uat-east", "checkout", "checkout app=worker,tier=web", "2h", "test / uat",
                        "k8s-cd/releases/test/uat/east/values.yaml"), null, null, false);
        EvidenceItem archive = new EvidenceItem(RepoArchiveName.of(cd), EvidenceItem.Kind.REPOSITORY, "files", null, 10,
                true);

        String without = TriagePrompt.build(request, List.of(), List.of(), List.of(), null, 0);
        String attached = TriagePrompt.build(request, List.of(archive),
                List.of(new Attachment(RepoArchiveName.of(cd), "u", 1)), List.of("2 pods, 1 unhealthy."), null, 0);
        String parts = TriagePrompt.build(request, List.of(archive), List.of(
                new Attachment(RepoArchiveName.part(cd, 1), "u", 1), new Attachment(RepoArchiveName.part(cd, 2), "u", 1)),
                List.of(), null, 0);
        String inline = TriagePrompt.build(request, List.of(archive), List.of(), List.of(), "Do the steps.", 3);

        assertThat(without).contains("could not package it");
        assertThat(attached).contains("attached as repo-acme__checkout-cd@release.zip", "- workload: checkout",
                "- pods matching: app=worker,tier=web", "- environment: test / uat", "- oc context: uat-east",
                "k8s-cd/releases/test/uat/east/values.yaml", "logs cover the last 2h",
                "## What the collecting app noticed\n- 2 pods, 1 unhealthy.", "patch field",
                "```" + TriagePrompt.REQUEST_BLOCK, "## Keep the person posted",
                // nothing was collected from the cluster, and a playbook kept in Devin would send it looking
                "No cluster evidence comes with this session", "Ask for what you need from the cluster")
                .doesNotContain("Files cannot be uploaded", "The evidence was collected for you");
        assertThat(parts).contains("repo-acme__checkout-cd@release.zip, repo-acme__checkout-cd@release.part2.zip "
                + "(unzip all parts into one folder)");
        assertThat(inline).contains("its files follow as text", "the evidence follows as 3 messages",
                TriagePrompt.END_OF_EVIDENCE, "## How to work (playbook)\nDo the steps.");
        assertThat(TriagePrompt.title(request)).isEqualTo("Triage: Pods crash");

        // with no cluster there is nothing the app could fetch, so Devin is not told to ask
        DevinTriageRequest codeOnly = DevinTriageRequest.of(null, "Build fails", List.of(), List.of(cd), null, null, null,
                false);
        assertThat(TriagePrompt.build(codeOnly, List.of(), List.of(), List.of(), null, 0))
                .contains("Work from the description and the repositories.")
                .doesNotContain(TriagePrompt.REQUEST_BLOCK);
    }

    @Test
    void thePromptTellsDevinWhatThePersonsMachineCanRunFromWhatEachKindOffers() {
        RepoTarget code = new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null);
        ClusterTarget cluster = new ClusterTarget("uat-east", "checkout", "checkout", "2h", null, null);
        DevinTriageRequest request = DevinTriageRequest.of(null, "Pods crash", List.of(), List.of(code), cluster, null,
                null, false);
        RelayOffer shell = new RelayOffer(List.of("grep -rn \"<text>\" checkout/", "curl -sS -i --max-time 20 https://<host>/<path>"),
                "  Shell commands: any command line, in the folder with checkout.  ");
        RelayOffer queries = new RelayOffer(List.of("sql select 1"), "Read-only database queries.");

        String prompt = TriagePrompt.build(request, List.of(), List.of(), List.of(), null, 0,
                List.of(RelayOffer.readOnlyOc(), shell, queries));

        // one section, one block with the examples of every kind, one line of rules per kind
        assertThat(prompt).containsOnlyOnce(TriagePrompt.RELAY_HEADING).contains("""
                ```triage-request
                oc logs <pod> -c <container> --previous --tail 500
                oc get configmap <name> -o yaml
                grep -rn "<text>" checkout/
                curl -sS -i --max-time 20 https://<host>/<path>
                sql select 1
                ```
                """, "\n- Read-only oc commands, for what the cluster shows.",
                "\n- Shell commands: any command line, in the folder with checkout.\n", "\n- Read-only database queries.\n",
                // what holds for every kind
                "You work in your own machine", "then wait for the answer", "at most 10 lines in one block",
                "Some requests wait for the person to approve them, so say in one sentence before the block why",
                "Never ask for passwords, tokens, keys or the contents of secrets", "masked as [redacted]",
                "A command that is refused comes back with the reason",
                "that no command on their machine can (access, a decision)");
        assertThat(prompt.indexOf(TriagePrompt.RELAY_HEADING)).isLessThan(prompt.indexOf("## Keep the person posted"));

        // the prompt as it was built before there were kinds offers read-only oc, and only with a cluster
        assertThat(TriagePrompt.build(request, List.of(), List.of(), List.of(), null, 0))
                .isEqualTo(TriagePrompt.build(request, List.of(), List.of(), List.of(), null, 0,
                        List.of(RelayOffer.readOnlyOc())));

        // nothing on offer: no section, and nothing that sends Devin asking
        String nothing = TriagePrompt.build(request, List.of(), List.of(), List.of(), null, 3, List.of());
        assertThat(nothing).doesNotContain(TriagePrompt.RELAY_HEADING, TriagePrompt.REQUEST_BLOCK)
                .contains("the evidence follows as 3 messages");

        // evidence that follows as messages can get lost on the way: Devin asks instead of waiting for it
        assertThat(TriagePrompt.build(request, List.of(), List.of(), List.of(), null, 3, List.of(shell)))
                .contains("If one of them has not arrived, do not wait for it: ask for what you still need with a "
                        + "triage-request block");

        // no cluster, but this machine can still search a checkout or make an HTTP call
        DevinTriageRequest codeOnly = DevinTriageRequest.of(null, "Build fails", List.of(), List.of(code), null, null,
                null, false);
        assertThat(TriagePrompt.build(codeOnly, List.of(), List.of(), List.of(), null, 0, List.of(shell)))
                .contains("Work from the description and the repositories, and ask for what only the person's machine "
                        + "can reach with a triage-request block", TriagePrompt.RELAY_HEADING)
                .doesNotContain("oc logs <pod>", "Ask for what you need from the cluster");
    }

    @Test
    void thePromptSaysWhatDevinHasAndWhatItDoesNot() {
        RepoTarget code = new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null);
        ClusterTarget cluster = new ClusterTarget("uat-east", "checkout", "checkout", "2h", null, null);
        EvidenceItem bundle = new EvidenceItem(EvidenceBundle.NAME, EvidenceItem.Kind.BUNDLE, "cluster evidence", null,
                10, true);
        EvidenceItem first = new EvidenceItem("screenshot-1.png", EvidenceItem.Kind.IMAGE, "Screenshot from the user",
                null, 10, true);
        EvidenceItem second = new EvidenceItem("screenshot-2.png", EvidenceItem.Kind.IMAGE, "Screenshot from the user",
                null, 10, true);

        // the bundle and one of two pictures arrived
        String some = TriagePrompt.build(DevinTriageRequest.of(null, "Pods crash", List.of(), List.of(code), cluster,
                null, null, false), List.of(bundle, first, second), List.of(new Attachment(EvidenceBundle.NAME, "u", 1),
                        new Attachment("screenshot-1.png", "u", 1)), List.of(), null, 0);
        assertThat(some).contains("The evidence was collected for you", "Start with MANIFEST.md",
                "## Pictures you do not have\nThe person attached a screenshot (screenshot-2.png), but this connection "
                        + "could not carry it.")
                .doesNotContain("No cluster evidence comes with this session");

        // nothing arrived and nothing was written: the picture was the whole description
        String none = TriagePrompt.build(DevinTriageRequest.of(null, "", List.of(), List.of(code), null, null, null,
                false), List.of(first, second), List.of(), List.of(), null, 0);
        assertThat(none).contains("ask the person what the problem is", "no MANIFEST.md",
                "The person attached 2 screenshots (screenshot-1.png, screenshot-2.png), but this connection could not "
                        + "carry them.", "ask the person to describe what they show")
                .doesNotContain("see the attached screenshots");

        // the pictures arrived and say it all
        String pictures = TriagePrompt.build(DevinTriageRequest.of(null, "", List.of(), List.of(code), null, null, null,
                false), List.of(first), List.of(new Attachment("screenshot-1.png", "u", 1)), List.of(), null, 0);
        assertThat(pictures).contains("see the attached screenshots").doesNotContain("Pictures you do not have");
    }

    @Test
    void readsDevinsPlanFromItsStructuredOutput() throws Exception {
        DevinProgress progress = DevinProgress.from(MAPPER.readTree("""
                {"summary": "", "progress": {"now": "  Reading\\nthe logs ", "steps": [
                  {"text": "Read the evidence", "status": "completed"},
                  {"title": "Compare the config", "status": "In Progress"},
                  "Open a pull request",
                  {"text": "  ", "status": "done"},
                  {"text": "Ask for access", "status": "cancelled"}]}}"""));

        assertThat(progress.now()).isEqualTo("Reading the logs");
        assertThat(progress.steps()).containsExactly(new DevinProgress.Step("Read the evidence", DevinProgress.DONE),
                new DevinProgress.Step("Compare the config", DevinProgress.IN_PROGRESS),
                new DevinProgress.Step("Open a pull request", DevinProgress.PENDING),
                new DevinProgress.Step("Ask for access", DevinProgress.SKIPPED));
        assertThat(progress.unfinished()).isTrue();
        // a step is new when it was not in progress at the check before
        assertThat(progress.startedSince(null)).extracting(DevinProgress.Step::text).containsExactly("Compare the config");
        assertThat(progress.startedSince(progress)).isEmpty();

        // nothing usable is no progress, and a long plan or a long sentence is cut
        assertThat(DevinProgress.from(null)).isNull();
        assertThat(DevinProgress.from(MAPPER.readTree("{\"progress\": \"working\"}"))).isNull();
        assertThat(DevinProgress.from(MAPPER.readTree("{\"progress\": {\"steps\": []}}"))).isNull();
        com.fasterxml.jackson.databind.node.ObjectNode many = MAPPER.createObjectNode();
        com.fasterxml.jackson.databind.node.ArrayNode steps = many.putObject("progress").put("now", "x".repeat(900))
                .putArray("steps");
        for (int i = 0; i < 40; i++) {
            steps.addObject().put("text", "step " + i).put("status", "done");
        }
        DevinProgress cut = DevinProgress.from(many);
        assertThat(cut.steps()).hasSize(DevinProgress.MAX_STEPS);
        assertThat(cut.now()).hasSize(DevinProgress.MAX_CHARS).endsWith("…");
        assertThat(cut.unfinished()).isFalse();
    }

    @Test
    void aSummaryOfWhereDevinStandsIsNotItsAnswer() throws Exception {
        JsonNode midway = MAPPER.readTree("""
                {"summary": "Looking at the pricing client", "root_cause": "",
                 "progress": {"steps": [{"text": "Read the logs", "status": "in_progress"}]}}""");
        JsonNode concluded = MAPPER.readTree("""
                {"summary": "Wrong port", "root_cause": "",
                 "progress": {"steps": [{"text": "Read the logs", "status": "done"}]}}""");
        JsonNode rootCause = MAPPER.readTree("""
                {"summary": "", "root_cause": "PRICING_URL points at port 8080",
                 "progress": {"steps": [{"text": "Open a pull request", "status": "pending"}]}}""");

        assertThat(SessionStage.answered(session("running", "waiting_for_user", midway))).isFalse();
        assertThat(SessionStage.answered(session("running", "waiting_for_user", concluded))).isTrue();
        assertThat(SessionStage.answered(session("running", "waiting_for_user", rootCause))).isTrue();
        // Devin stopped to ask while its plan is open: the person is needed, the session is not done
        assertThat(SessionStage.of(session("running", "waiting_for_user", midway), TriageStage.RUNNING, false).stage())
                .isEqualTo(TriageStage.NEEDS_YOU);
    }

    @Test
    void theSkillsThePersonAttachedAreInThePromptAndCapped() {
        RepoTarget code = new RepoTarget("acme/checkout", "main", RepoTarget.Role.CODE, true, null);
        List<Guidance> picked = new java.util.ArrayList<>();
        picked.add(new Guidance("Crash loop\nsecond line", "1. Read the previous log.\n2. Compare the config map."));
        picked.add(new Guidance(" ", "Name the file and the line."));
        picked.add(new Guidance("Empty", "  "));
        picked.add(null);
        for (int extra = 0; extra < 6; extra++) {
            picked.add(new Guidance("Extra " + extra, "x".repeat(Guidance.MAX_BODY_CHARS + 50)));
        }
        DevinTriageRequest request = new DevinTriageRequest(null, "Pods crash", List.of(), List.of(code), null, null,
                null, true, false, null, picked);

        // an empty skill and a missing one are dropped before the cap counts
        assertThat(request.skills()).hasSize(DevinTriageRequest.MAX_SKILLS).extracting(Guidance::name)
                .containsExactly("Crash loop", "Skill", "Extra 0", "Extra 1", "Extra 2");
        assertThat(request.skills().get(2).body()).hasSize(Guidance.MAX_BODY_CHARS + "\n[cut]".length());
        String prompt = TriagePrompt.build(request, List.of(), List.of(), List.of(), "Do the steps.", 0);
        assertThat(prompt).contains("## Skills the person attached", "### Crash loop\n1. Read the previous log.",
                "### Skill\nName the file and the line.");
        assertThat(prompt.indexOf("## How to work (playbook)")).isLessThan(prompt.indexOf("## Skills the person"));
        assertThat(prompt.indexOf("## Skills the person")).isLessThan(prompt.indexOf("## When you finish"));
        // the review copy and the stored copy keep them
        assertThat(request.withReview().skills()).isEqualTo(request.skills());
        assertThat(request.withoutImageData().skills()).isEqualTo(request.skills());

        DevinTriageRequest none = DevinTriageRequest.of(null, "Pods crash", List.of(), List.of(code), null, null, null,
                false);
        assertThat(TriagePrompt.build(none, List.of(), List.of(), List.of(), null, 0)).doesNotContain("## Skills");
    }

    @Test
    void repositoryArchivesKeepTheirNameAcrossParts() {
        RepoTarget cd = new RepoTarget("acme/checkout-cd", "release", RepoTarget.Role.DEPLOY, false, null);
        RepoTarget other = new RepoTarget("acme/checkout", "release", RepoTarget.Role.CODE, false, null);

        assertThat(RepoArchiveName.part(cd, 1)).isEqualTo(RepoArchiveName.of(cd));
        assertThat(RepoArchiveName.part(cd, 3)).isEqualTo("repo-acme__checkout-cd@release.part3.zip");
        assertThat(RepoArchiveName.belongsTo(cd, RepoArchiveName.part(cd, 3))).isTrue();
        assertThat(RepoArchiveName.belongsTo(other, RepoArchiveName.part(cd, 3))).isFalse();
        assertThat(RepoArchiveName.belongsTo(cd, "triage-evidence.zip")).isFalse();
    }

    @Test
    void readsOnlyTheCommandsDevinPutInARequestBlock() {
        String message = """
                I looked at the logs. You could also run `oc delete pod x` but please do not.

                ```triage-request
                $ oc logs checkout-1 -c app --previous --tail 500
                oc get configmap "checkout config" -o jsonpath='{.data}'
                # a comment
                kubectl describe pod checkout-1
                oc logs checkout-1 -c app --previous --tail 500
                rm -rf /
                oc get pods | grep checkout
                curl -sS -i --max-time 20 \\
                    https://pricing.example.test/health
                grep -rn "PRICING_URL" checkout-cd/
                ```

                and separately

                ~~~oc-request
                oc get events
                ~~~

                ```bash
                oc get secrets
                ```
                """;

        // every line of a block is a command line, as it was written: what kind it is, is decided later
        assertThat(EvidenceRequestParser.parse(message)).containsExactly(
                "oc logs checkout-1 -c app --previous --tail 500",
                "oc get configmap \"checkout config\" -o jsonpath='{.data}'",
                "kubectl describe pod checkout-1",
                "rm -rf /",
                "oc get pods | grep checkout",
                // a line that ends with a backslash goes on in the next
                "curl -sS -i --max-time 20 https://pricing.example.test/health",
                "grep -rn \"PRICING_URL\" checkout-cd/",
                "oc get events");
        assertThat(EvidenceRequestParser.commandLine("oc get configmap \"checkout config\" -o jsonpath='{.data}'"))
                .containsExactly("get", "configmap", "checkout config", "-o", "jsonpath={.data}");
        assertThat(EvidenceRequestParser.commandLine("grep -rn oc .")).isEmpty();
        assertThat(EvidenceRequestParser.parse("```triage-request\necho one \\\n```")).containsExactly("echo one");
        assertThat(EvidenceRequestParser.parse("No block here: oc get pods")).isEmpty();
        assertThat(EvidenceRequestParser.parse(null)).isEmpty();
        assertThat(EvidenceRequestParser.parse("```triage-request\n" + "oc get pods -l n=%d\n".repeat(1)
                + "oc get pod p1\noc get pod p2\noc get pod p3\noc get pod p4\noc get pod p5\noc get pod p6\n"
                + "oc get pod p7\noc get pod p8\noc get pod p9\noc get pod p10\noc get pod p11\n```"))
                .hasSize(EvidenceRequest.MAX_COMMANDS);
        assertThat(EvidenceRequestParser.commandLine("oc")).isEmpty();
        assertThat(EvidenceRequestParser.commandLine("  oc   status ")).containsExactly("status");
    }

    @Test
    void splitsWorkloadsButKeepsASelectorWhole() {
        assertThat(ClusterTarget.of(null, "ns", "checkout, statefulset/db  app=a,tier=b ,pricing", null).workloads())
                .containsExactly("checkout", "statefulset/db", "app=a,tier=b", "pricing");
        assertThat(ClusterTarget.of(null, "ns", "a,a b", null).workloads()).containsExactly("a", "b");
        assertThat(ClusterTarget.of(null, "ns", "a b c d e f g h", null).workloads())
                .hasSize(ClusterTarget.MAX_WORKLOADS);
        assertThat(ClusterTarget.of(null, "ns", " ", null).workloads()).isEmpty();
        assertThat(ClusterTarget.none().present()).isFalse();
    }

    @Test
    void recognisesProductionButNotNonProduction() {
        Pattern production = new DevinProperties.Review(null).pattern();

        for (String name : List.of("checkout-prod", "prod", "PROD-east", "checkout-production", "app-prd-1", "Prod",
                "prod2")) {
            assertThat(ProductionGuard.reason(production, ClusterTarget.of(null, name, null, null))).as(name)
                    .contains(name, "looks like production");
        }
        for (String name : List.of("checkout-uat", "checkout-preprod", "pre-prod", "nonprod", "non-prod-east",
                "product-catalog", "reproduce", "dev")) {
            assertThat(ProductionGuard.reason(production, ClusterTarget.of(null, name, null, null))).as(name).isNull();
        }
        // the cluster login and the environment's name count too
        assertThat(ProductionGuard.reason(production, ClusterTarget.of("ocp-prod-west", "checkout", null, null)))
                .startsWith("The cluster login ocp-prod-west");
        assertThat(ProductionGuard.reason(production, new ClusterTarget(null, "checkout", null, null, "prod / Prod",
                null))).startsWith("The environment prod / Prod");
        // it can be switched off, or told what production is called here
        assertThat(new DevinProperties.Review("off").pattern()).isNull();
        assertThat(ProductionGuard.reason(new DevinProperties.Review("live$").pattern(),
                ClusterTarget.of(null, "checkout-live", null, null))).isNotNull();
        assertThat(ProductionGuard.reason(production, ClusterTarget.none())).isNull();
    }
}
