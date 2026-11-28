package com.triage.agent.devin.application;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.devin.domain.ClusterTarget;
import com.triage.agent.devin.domain.EvidenceItem;

import reactor.core.publisher.Mono;

/**
 * Gathers cluster evidence for Devin, which cannot reach the cluster itself. Every command goes
 * through the same read-only policy and redaction as the commands Copilot asks for, and runs with
 * the user's own oc login. One file per command, each starting with the command line.
 */
class EvidenceCollector {

    /** Thrown when the oc login is missing or expired: retrying cannot help, the user must log in. */
    static class LoginExpiredException extends RuntimeException {
        LoginExpiredException(String message) {
            super(message);
        }
    }

    record Pod(String name, String phase, boolean ready, int restarts) {
        boolean unhealthy() {
            return !ready || restarts > 0 || !("Running".equals(phase) || "Succeeded".equals(phase));
        }
    }

    private static final String LOGIN_EXPIRED = "login for this cluster is missing or has expired";

    private final ClusterInboundPort cluster;
    private final ObjectMapper mapper;
    private final int tailLines;
    private final int maxChars;
    private final int maxPods;

    EvidenceCollector(ClusterInboundPort cluster, ObjectMapper mapper, int tailLines, int maxChars, int maxPods) {
        this.cluster = cluster;
        this.mapper = mapper;
        this.tailLines = tailLines;
        this.maxChars = maxChars;
        this.maxPods = maxPods;
    }

    /**
     * Runs the commands one after another (so a slow cluster is not flooded), writing each result
     * into {@code folder}. {@code progress} hears about each file as it lands.
     */
    Mono<List<EvidenceItem>> collect(ClusterTarget target, Path folder, Consumer<EvidenceItem> progress) {
        if (!target.present()) {
            return Mono.just(List.of());
        }
        Run run = new Run(target, folder, progress);
        return run.gather().thenReturn(run.items).map(List::copyOf);
    }

    private final class Run {
        final ClusterTarget target;
        final Path folder;
        final Consumer<EvidenceItem> progress;
        final List<EvidenceItem> items = new ArrayList<>();
        int sequence;

        Run(ClusterTarget target, Path folder, Consumer<EvidenceItem> progress) {
            this.target = target;
            this.folder = folder;
            this.progress = progress;
        }

        Mono<Void> gather() {
            Mono<String> selector;
            String workload = target.workload();
            if (workload == null) {
                selector = Mono.just("");
            } else if (target.workloadIsSelector()) {
                selector = Mono.just(workload);
            } else {
                selector = deployment(workload);
            }
            return selector.flatMap(labels -> pods(labels)
                    .flatMap(pods -> perPod(pods, !labels.isEmpty()))
                    .then(run(EvidenceItem.Kind.CLUSTER, "events", "Recent events in the namespace, oldest first",
                            List.of("get", "events", "--sort-by=.lastTimestamp")))
                    .then(run(EvidenceItem.Kind.CLUSTER, "services-routes", "Services, routes, autoscalers, "
                            + "disruption budgets and config maps (names only)",
                            List.of("get", "service,route,hpa,pdb,configmap", "-o", "wide")))
                    .then());
        }

        /** Describes the deployment and returns its pod selector, or {@code app=<name>} as a guess. */
        Mono<String> deployment(String name) {
            return run(EvidenceItem.Kind.CLUSTER, "deployment-" + name, "The deployment as JSON (env values redacted)",
                    List.of("get", "deployment", name, "-o", "json"))
                    .flatMap(outcome -> {
                        String labels = outcome.kind() == OcOutcome.Kind.OK ? selectorOf(outcome.text()) : "";
                        Mono<OcOutcome> describe = run(EvidenceItem.Kind.CLUSTER, "describe-deployment-" + name,
                                "oc describe of the deployment", List.of("describe", "deployment", name));
                        Mono<OcOutcome> history = run(EvidenceItem.Kind.CLUSTER, "rollout-history-" + name,
                                "Rollout history of the deployment", List.of("rollout", "history", "deployment/" + name));
                        return describe.then(history).thenReturn(labels.isEmpty() ? "app=" + name : labels);
                    });
        }

        Mono<List<Pod>> pods(String labels) {
            List<String> table = new ArrayList<>(List.of("get", "pods", "-o", "wide"));
            List<String> json = new ArrayList<>(List.of("get", "pods", "-o", "json"));
            if (!labels.isEmpty()) {
                table.addAll(List.of("-l", labels));
                json.addAll(List.of("-l", labels));
            }
            String what = labels.isEmpty() ? "Pods in the namespace" : "Pods matching " + labels;
            return run(EvidenceItem.Kind.CLUSTER, "pods", what, table)
                    .then(cluster.runReadOnly(withTarget(json), maxChars))
                    .map(outcome -> outcome.kind() == OcOutcome.Kind.OK ? parsePods(outcome.text()) : List.<Pod>of());
        }

        Mono<Void> perPod(List<Pod> pods, boolean selected) {
            List<Pod> chosen = pods.stream()
                    .filter(pod -> selected || pod.unhealthy())
                    .sorted(Comparator.comparing(Pod::unhealthy).reversed().thenComparing(Pod::restarts,
                            Comparator.reverseOrder()))
                    .limit(maxPods)
                    .toList();
            Mono<Void> chain = Mono.empty();
            for (Pod pod : chosen) {
                chain = chain.then(podEvidence(pod));
            }
            return chain;
        }

        Mono<Void> podEvidence(Pod pod) {
            List<String> logs = new ArrayList<>(List.of("logs", pod.name(), "--all-containers", "--timestamps",
                    "--tail", String.valueOf(tailLines)));
            if (target.since() != null) {
                logs.addAll(List.of("--since", target.since()));
            }
            Mono<OcOutcome> chain = run(EvidenceItem.Kind.CLUSTER, "describe-pod-" + pod.name(),
                    "oc describe of pod " + pod.name() + " (" + pod.phase() + ", " + pod.restarts() + " restarts)",
                    List.of("describe", "pod", pod.name()))
                    .then(run(EvidenceItem.Kind.LOGS, "logs-" + pod.name(), "Logs of pod " + pod.name()
                            + " (all containers, last " + tailLines + " lines)", logs));
            if (pod.restarts() > 0) {
                chain = chain.then(run(EvidenceItem.Kind.LOGS, "logs-previous-" + pod.name(),
                        "Logs of the previous, crashed run of pod " + pod.name(),
                        List.of("logs", pod.name(), "--all-containers", "--timestamps", "--previous", "--tail",
                                String.valueOf(tailLines))));
            }
            return chain.then();
        }

        Mono<OcOutcome> run(EvidenceItem.Kind kind, String slug, String description, List<String> args) {
            return cluster.runReadOnly(withTarget(args), maxChars).map(outcome -> {
                if (outcome.text().contains(LOGIN_EXPIRED)) {
                    throw new LoginExpiredException("Your oc login" + (target.context() == null ? ""
                            : " for " + target.context()) + " is missing or has expired. In Terminal, run oc login "
                            + "for that cluster, then start the triage again.");
                }
                String name = String.format("%02d-%s.txt", ++sequence, slug.replaceAll("[^A-Za-z0-9._-]+", "_"));
                byte[] bytes = (outcome.text() + "\n").getBytes(StandardCharsets.UTF_8);
                try {
                    Files.write(folder.resolve(name), bytes);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                EvidenceItem item = new EvidenceItem(name, kind, description, outcome.commandLine(), bytes.length,
                        outcome.kind() == OcOutcome.Kind.OK);
                items.add(item);
                progress.accept(item);
                return outcome;
            });
        }

        List<String> withTarget(List<String> args) {
            List<String> full = new ArrayList<>(args);
            full.addAll(List.of("-n", target.namespace()));
            if (target.context() != null) {
                full.addAll(List.of("--context", target.context()));
            }
            return full;
        }
    }

    /** The command output starts with "$ oc ..."; the JSON follows on the next line. */
    private JsonNode json(String outcomeText) {
        int start = outcomeText.indexOf('\n');
        String body = start < 0 ? "" : outcomeText.substring(start + 1);
        int brace = body.indexOf('{');
        if (brace < 0) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(body.substring(brace));
        } catch (IOException e) {
            return mapper.createObjectNode();
        }
    }

    String selectorOf(String outcomeText) {
        JsonNode labels = json(outcomeText).path("spec").path("selector").path("matchLabels");
        StringJoiner joined = new StringJoiner(",");
        for (Iterator<Map.Entry<String, JsonNode>> it = labels.fields(); it.hasNext();) {
            Map.Entry<String, JsonNode> entry = it.next();
            joined.add(entry.getKey() + "=" + entry.getValue().asText());
        }
        return joined.toString();
    }

    List<Pod> parsePods(String outcomeText) {
        List<Pod> pods = new ArrayList<>();
        for (JsonNode item : json(outcomeText).path("items")) {
            String name = item.path("metadata").path("name").asText("");
            if (name.isEmpty()) {
                continue;
            }
            boolean ready = true;
            int restarts = 0;
            for (JsonNode status : item.path("status").path("containerStatuses")) {
                ready &= status.path("ready").asBoolean(false);
                restarts += status.path("restartCount").asInt(0);
            }
            if (!item.path("status").has("containerStatuses")) {
                ready = false;
            }
            pods.add(new Pod(name, item.path("status").path("phase").asText("Unknown"), ready, restarts));
        }
        return pods;
    }
}
