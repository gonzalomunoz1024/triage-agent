package com.triage.agent.devin.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.UnaryOperator;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.cluster.domain.OcPolicy;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.TriagePrompt;

/** The parts of gathering and sending evidence that are worth checking on their own. */
class EvidencePiecesTest {

    @TempDir
    Path folder;

    // ── pods ─────────────────────────────────────────────────────────────────

    @Test
    void thePodQueryPassesTheReadOnlyPolicy() {
        List<String> args = List.of("get", "pods", "--no-headers", "-o", EvidenceCollector.POD_COLUMNS, "-l",
                "app=checkout,tier=web", "-n", "checkout", "--context", "uat-east");

        assertThat(EvidenceCollector.POD_COLUMNS.length()).isLessThanOrEqualTo(400);
        assertThat(OcPolicy.check(args)).isInstanceOf(OcPolicy.Allowed.class);
    }

    @Test
    void readsPodsFromTheTable() {
        List<EvidenceCollector.Pod> pods = EvidenceCollector.parsePods("""
                $ oc get pods --no-headers -o custom-columns=...
                checkout-7d9f8-abcde   Running     app,istio-proxy   false,true   4,0      CrashLoopBackOff   Error,Completed   init-db   1
                checkout-7d9f8-fghij   Running     app,istio-proxy   true,true    0,0      <none>             <none>            init-db   0
                db-0                   Running     db                true         0        <none>             <none>            <none>    <none>
                starting-1             Pending     <none>            <none>       <none>   <none>             <none>            <none>    <none>
                stuck-init-2           Pending     app               false        0        PodInitializing    <none>            wait      3
                report-job-x7k2p       Succeeded   report            false        0        <none>             Completed         <none>    <none>
                [output cut]
                not a pod line
                """);

        assertThat(pods).extracting(EvidenceCollector.Pod::name).containsExactly("checkout-7d9f8-abcde",
                "checkout-7d9f8-fghij", "db-0", "starting-1", "stuck-init-2", "report-job-x7k2p");
        EvidenceCollector.Pod crashing = pods.get(0);
        assertThat(crashing.unhealthy()).isTrue();
        assertThat(crashing.restarts()).isEqualTo(5);
        assertThat(crashing.containers()).extracting(EvidenceCollector.Container::name)
                .containsExactly("init-db", "app", "istio-proxy");
        assertThat(crashing.containers().get(0).init()).isTrue();
        assertThat(crashing.summary()).isEqualTo("checkout-7d9f8-abcde: Running, not ready, 5 restarts; waiting: "
                + "CrashLoopBackOff; last exit: Error, Completed");
        assertThat(pods.get(1).unhealthy()).isFalse();
        assertThat(pods.get(2).unhealthy()).isFalse();
        // a pod that has not started any container is not healthy
        assertThat(pods.get(3).unhealthy()).isTrue();
        assertThat(pods.get(4).unhealthy()).isTrue();
        // a job that finished is not a problem
        assertThat(pods.get(5).unhealthy()).isFalse();
        // replicas of one workload are one group
        assertThat(pods.get(0).group()).isEqualTo(pods.get(1).group()).isEqualTo("checkout-7d9f8");
        assertThat(pods.get(2).group()).isEqualTo("db");
    }

    @Test
    void namesAFollowUpFileAfterWhatTheCommandLooksAt() {
        assertThat(EvidenceCollector.nameWords(List.of("logs", "checkout-1", "-c", "app", "--previous", "--tail", "200",
                "-n", "checkout", "--context", "uat-east"))).containsExactly("logs", "checkout-1");
        assertThat(EvidenceCollector.nameWords(List.of("get", "configmap", "checkout-config", "-o", "yaml", "-n",
                "checkout"))).containsExactly("get", "configmap", "checkout-config");
        assertThat(EvidenceCollector.nameWords(List.of("get", "pods", "--tail=5", "-A"))).containsExactly("get", "pods");
    }

    // ── a repository in parts ────────────────────────────────────────────────

    @Test
    void splitsALargeRepositoryIntoPartsThatEachFitAnUpload() throws IOException {
        Path checkout = Files.createDirectories(folder.resolve("checkout"));
        Random random = new Random(7);
        for (int i = 0; i < 40; i++) {
            // text that does not compress, so the parts really fill up
            StringBuilder text = new StringBuilder();
            while (text.length() < 20_000) {
                text.append(Long.toHexString(random.nextLong())).append('\n');
            }
            Files.writeString(checkout.resolve("file-" + i + ".txt"), text);
        }
        Files.writeString(checkout.resolve("settings.yaml"), "password: hunter2hunter2\naccount: ACC-12345678\n");
        long partBytes = 200_000;
        RepoPackager packager = new RepoPackager(64 * 1024, 5_000_000, partBytes,
                text -> text.replaceAll("ACC-[0-9]{8}", "[redacted]"));

        RepoPackager.Result result = packager.pack(checkout, "checkout-cd",
                part -> folder.resolve("repo.part" + part + ".zip"));

        assertThat(result.archives().size()).isGreaterThan(1);
        assertThat(result.files()).isEqualTo(41);
        List<String> entries = new ArrayList<>();
        for (Path archive : result.archives()) {
            assertThat(Files.size(archive)).isLessThanOrEqualTo(partBytes);
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                zip.stream().forEach(entry -> entries.add(entry.getName()));
            }
        }
        // every file is in exactly one part, and the report is in the last
        assertThat(entries).doesNotHaveDuplicates().hasSize(42).contains("checkout-cd/file-0.txt",
                "checkout-cd/file-39.txt");
        Path last = result.archives().get(result.archives().size() - 1);
        try (ZipFile zip = new ZipFile(last.toFile())) {
            String report = new String(zip.getInputStream(zip.getEntry("checkout-cd/" + RepoPackager.REPORT))
                    .readAllBytes(), StandardCharsets.UTF_8);
            assertThat(report).contains("this archive came in " + result.archives().size() + " parts");
        }
        for (Path archive : result.archives()) {
            try (ZipFile zip = new ZipFile(archive.toFile())) {
                var settings = zip.getEntry("checkout-cd/settings.yaml");
                if (settings != null) {
                    assertThat(new String(zip.getInputStream(settings).readAllBytes(), StandardCharsets.UTF_8))
                            .doesNotContain("hunter2", "ACC-12345678");
                }
            }
        }
    }

    @Test
    void refusesARepositoryThatIsTooLargeAndLeavesNothingBehind() throws IOException {
        Path checkout = Files.createDirectories(folder.resolve("big"));
        Files.writeString(checkout.resolve("a.txt"), "x".repeat(600));
        Files.writeString(checkout.resolve("b.txt"), "y".repeat(600));
        RepoPackager packager = new RepoPackager(64 * 1024, 1_000, 1_000_000, UnaryOperator.identity());

        assertThatThrownBy(() -> packager.pack(checkout, "big", part -> folder.resolve("big.part" + part + ".zip")))
                .isInstanceOf(RepoPackager.TooLargeException.class).hasMessageContaining("max-repo-megabytes");
        try (var files = Files.list(folder)) {
            assertThat(files.map(path -> path.getFileName().toString())).noneMatch(name -> name.endsWith(".zip"));
        }
    }

    // ── evidence as messages ─────────────────────────────────────────────────

    private EvidenceItem file(String name, EvidenceItem.Kind kind, String text) throws IOException {
        Files.writeString(folder.resolve(name), text);
        return new EvidenceItem(name, kind, "what " + name + " is", null, text.length(), true);
    }

    @Test
    void sendsWhatMattersMostFirstAndKeepsTheEndOfALog() throws IOException {
        StringBuilder log = new StringBuilder("$ oc logs checkout-1 -c app --previous\n");
        for (int i = 0; i < 4_000; i++) {
            log.append("2026-01-01T10:00:00Z INFO request ").append(i).append(" handled in 12 ms\n");
        }
        log.append("2026-01-01T10:05:00Z ERROR the line that explains the crash\n");
        List<EvidenceItem> items = List.of(
                file("01-pods.txt", EvidenceItem.Kind.CLUSTER, "$ oc get pods\n" + "pod line\n".repeat(2_000)),
                file("05-logs-checkout-1-app.txt", EvidenceItem.Kind.LOGS, "$ oc logs checkout-1 -c app\nstarting\n"),
                file("06-logs-previous-checkout-1-app.txt", EvidenceItem.Kind.LOGS, log.toString()),
                file("09-events-warnings.txt", EvidenceItem.Kind.CLUSTER, "$ oc get events\nBackOff restarting\n"),
                file("MANIFEST.md", EvidenceItem.Kind.MANIFEST, "# Evidence\nwhat is here\n"),
                new EvidenceItem("screenshot-1.png", EvidenceItem.Kind.IMAGE, "a screenshot", null, 10, true),
                new EvidenceItem("triage-evidence.zip", EvidenceItem.Kind.BUNDLE, "the bundle", null, 10, true));

        InlineEvidence.Result result = InlineEvidence.build(folder, items, 30_000, 8_000);

        String all = String.join("\n", result.messages());
        assertThat(result.messages().size()).isGreaterThan(1);
        assertThat(result.messages()).allSatisfy(message -> assertThat(message.length()).isLessThanOrEqualTo(8_000));
        assertThat(all.length()).isLessThan(36_000);
        // order: what explains the bundle, then warnings, then the crashed run
        assertThat(all.indexOf("### MANIFEST.md")).isLessThan(all.indexOf("### 09-events-warnings.txt"));
        assertThat(all.indexOf("### 09-events-warnings.txt")).isLessThan(all.indexOf("### 06-logs-previous"));
        assertThat(all.indexOf("### 06-logs-previous")).isLessThan(all.indexOf("### 01-pods.txt"));
        // a long log keeps its command line and its end, where the crash is
        assertThat(all).contains("$ oc logs checkout-1 -c app --previous\n[cut: the last ",
                "ERROR the line that explains the crash").doesNotContain("request 0 handled");
        // a listing keeps its start
        assertThat(all).contains("[cut: the first ");
        assertThat(result.messages().get(0)).startsWith("Evidence part 1 of " + result.messages().size());
        String last = result.messages().get(result.messages().size() - 1);
        assertThat(last).endsWith(TriagePrompt.END_OF_EVIDENCE).contains("Not sent:",
                "screenshot-1.png (an image cannot be sent as text)", TriagePrompt.REQUEST_BLOCK);
        assertThat(result.leftOut()).noneMatch(line -> line.contains("triage-evidence.zip"));
    }

    @Test
    void noMessageIsLongerThanItsSizeWhateverIsLeftOut() throws IOException {
        // long logs, a long output with few line ends, and many pictures that cannot go as text
        List<EvidenceItem> items = new ArrayList<>();
        items.add(file("MANIFEST.md", EvidenceItem.Kind.MANIFEST, "# Evidence\n" + "- a file\n".repeat(400)));
        for (int i = 0; i < 6; i++) {
            items.add(file("0" + i + "-logs-checkout-" + i + "-app.txt", EvidenceItem.Kind.LOGS,
                    "$ oc logs checkout-" + i + "\n" + ("2026-01-01T10:00:00Z INFO " + "x".repeat(180) + "\n").repeat(600)));
        }
        items.add(file("10-describe-pod-checkout-1.txt", EvidenceItem.Kind.CLUSTER, "y".repeat(90_000)));
        for (int i = 0; i < 60; i++) {
            items.add(new EvidenceItem("screenshot-" + i + "-of-the-page-as-it-looked-when-it-failed.png",
                    EvidenceItem.Kind.IMAGE, "a screenshot", null, 10, true));
        }

        for (int size : new int[] {2_000, 4_000, 25_000}) {
            InlineEvidence.Result result = InlineEvidence.build(folder, items, 300_000, size);

            assertThat(result.messages()).hasSizeGreaterThan(2).allSatisfy(message -> assertThat(message.length())
                    .as("a message of at most %s characters", size).isLessThanOrEqualTo(size));
            String last = result.messages().get(result.messages().size() - 1);
            assertThat(last).startsWith("Evidence part " + result.messages().size() + " of "
                    + result.messages().size()).endsWith(TriagePrompt.END_OF_EVIDENCE).contains("Not sent:");
        }
        // what does not fit in the list of what was left out is counted, not dropped without a word
        String small = String.join("\n", InlineEvidence.build(folder, items, 300_000, 2_000).messages());
        assertThat(small).containsPattern("- and \\d+ more\\n");
        // with room, everything left out is named
        String roomy = String.join("\n", InlineEvidence.build(folder, items, 300_000, 25_000).messages());
        assertThat(roomy).contains("screenshot-59-of-the-page-as-it-looked-when-it-failed.png").doesNotContain("- and ");
    }

    @Test
    void aSmallBundleIsOneMessage() throws IOException {
        List<EvidenceItem> items = List.of(file("MANIFEST.md", EvidenceItem.Kind.MANIFEST, "# Evidence\n"),
                file("01-pods.txt", EvidenceItem.Kind.CLUSTER, "$ oc get pods\ncheckout-1 Running\n"));

        InlineEvidence.Result result = InlineEvidence.build(folder, items, 300_000, 50_000);

        assertThat(result.messages()).hasSize(1);
        assertThat(result.leftOut()).isEmpty();
        assertThat(result.messages().get(0)).startsWith("Evidence part 1 of 1").contains("checkout-1 Running")
                .endsWith(TriagePrompt.END_OF_EVIDENCE).doesNotContain("Not sent:");
    }

    @Test
    void clipsFromTheRightEnd() {
        assertThat(InlineEvidence.clip("short", 100, true)).isEqualTo("short");
        assertThat(InlineEvidence.clip("a".repeat(50) + "\nlast line", 20, true)).endsWith("last line")
                .startsWith("[cut: the last ");
        assertThat(InlineEvidence.clip("first line\n" + "b".repeat(50), 20, false)).startsWith("first line")
                .endsWith("[cut: the first 20 of 61 characters]");
    }
}
