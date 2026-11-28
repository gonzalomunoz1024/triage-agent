package com.triage.agent.devin.application;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.devin.domain.ClusterTarget;
import com.triage.agent.devin.domain.EvidenceItem;

/**
 * Gathers cluster evidence for Devin, which cannot reach the cluster itself. Every command goes
 * through the same read-only policy and redaction as the commands Copilot asks for, and runs with
 * the user's own oc login. One file per command, each starting with the command line.
 *
 * <p>What it collects, in this order: the pods of the namespace; each named workload (its
 * definition, description, rollout history and the config maps it reads); for the pods that matter,
 * a description and the logs of every container on its own, plus the logs of the previous run of
 * each container that restarted; warning events, all events, the other workloads, services and
 * routes, quotas, and resource use. Commands run one after another, so a slow cluster is not flooded.
 *
 * <p>The calls block, so this runs on a worker thread.
 */
class EvidenceCollector {

    /** Thrown when the oc login is missing or expired: retrying cannot help, the user must log in. */
    static class LoginExpiredException extends RuntimeException {
        LoginExpiredException(String message) {
            super(message);
        }
    }

    record Container(String name, boolean init, boolean ready, int restarts) {
    }

    /**
     * @param waiting  why containers are waiting, for example CrashLoopBackOff; empty when none is
     * @param lastExit why containers last stopped, for example OOMKilled; empty when none has
     */
    record Pod(String name, String phase, List<Container> containers, String waiting, String lastExit) {

        boolean started() {
            return containers.stream().anyMatch(container -> !container.init());
        }

        boolean ready() {
            return started() && containers.stream().filter(container -> !container.init())
                    .allMatch(Container::ready);
        }

        int restarts() {
            return containers.stream().mapToInt(Container::restarts).sum();
        }

        /** A finished job pod is not a problem; anything else that is not running and ready is. */
        boolean unhealthy() {
            if ("Succeeded".equals(phase)) {
                return false;
            }
            return !ready() || restarts() > 0 || !"Running".equals(phase);
        }

        /** The name without the replica's own suffix, so two replicas of one workload look alike. */
        String group() {
            return name.replaceFirst("-[a-z0-9]{4,6}$", "").replaceFirst("-[0-9]+$", "");
        }

        String summary() {
            StringBuilder text = new StringBuilder(name).append(": ").append(phase);
            if (!"Succeeded".equals(phase)) {
                text.append(ready() ? ", ready" : ", not ready");
            }
            if (restarts() > 0) {
                text.append(", ").append(restarts()).append(restarts() == 1 ? " restart" : " restarts");
            }
            if (!waiting.isEmpty()) {
                text.append("; waiting: ").append(waiting);
            }
            if (!lastExit.isEmpty()) {
                text.append("; last exit: ").append(lastExit);
            }
            return text.toString();
        }
    }

    /**
     * @param items        the files written
     * @param observations what the app noticed while collecting, in plain sentences
     */
    record Collected(List<EvidenceItem> items, List<String> observations) {
    }

    /**
     * @param tailLines  log lines kept per container
     * @param maxChars   characters kept from one command
     * @param maxPods    pods looked at closely per workload
     * @param configMaps also read the config maps a workload refers to
     */
    record Limits(int tailLines, int maxChars, int maxPods, boolean configMaps) {
    }

    /**
     * One row per pod, with no headers. The lists (one entry per container) are comma separated and a
     * missing value is {@code <none>}. A table is used rather than JSON because the JSON of a large
     * namespace does not fit in one command's output.
     */
    static final String POD_COLUMNS = "custom-columns=N:.metadata.name,P:.status.phase"
            + ",C:.status.containerStatuses[*].name,R:.status.containerStatuses[*].ready"
            + ",X:.status.containerStatuses[*].restartCount"
            + ",W:.status.containerStatuses[*].state.waiting.reason"
            + ",T:.status.containerStatuses[*].lastState.terminated.reason"
            + ",I:.status.initContainerStatuses[*].name,J:.status.initContainerStatuses[*].restartCount";

    static final int MAX_TOTAL_PODS = 12;
    static final int MAX_CONFIG_MAPS = 6;
    static final int OTHER_UNHEALTHY_PODS = 2;
    static final int HEALTHY_SAMPLE = 3;
    private static final Duration COMMAND_WAIT = Duration.ofSeconds(120);
    private static final String LOGIN_EXPIRED = "login for this cluster is missing or has expired";
    private static final List<String> GUESSED_KINDS = List.of("deployment", "statefulset", "deploymentconfig",
            "daemonset");
    private static final Map<String, String> KIND_ALIASES = Map.ofEntries(
            Map.entry("deploy", "deployment"), Map.entry("deployments", "deployment"),
            Map.entry("sts", "statefulset"), Map.entry("statefulsets", "statefulset"),
            Map.entry("ds", "daemonset"), Map.entry("daemonsets", "daemonset"),
            Map.entry("dc", "deploymentconfig"), Map.entry("deploymentconfigs", "deploymentconfig"),
            Map.entry("jobs", "job"), Map.entry("cj", "cronjob"), Map.entry("cronjobs", "cronjob"),
            Map.entry("po", "pod"), Map.entry("pods", "pod"));
    private static final Set<String> KINDS = Set.of("deployment", "statefulset", "daemonset", "deploymentconfig",
            "job", "cronjob", "pod");
    private static final Set<String> WITH_ROLLOUT_HISTORY = Set.of("deployment", "statefulset", "daemonset",
            "deploymentconfig");

    private final ClusterInboundPort cluster;
    private final ObjectMapper mapper;
    private final Limits limits;
    private final UnaryOperator<String> redact;

    /** @param redact masks whatever else the user wants hidden; credentials are already masked */
    EvidenceCollector(ClusterInboundPort cluster, ObjectMapper mapper, Limits limits, UnaryOperator<String> redact) {
        this.cluster = cluster;
        this.mapper = mapper;
        this.limits = limits;
        this.redact = redact;
    }

    /** Collects everything for {@code target} into {@code folder}. {@code progress} hears about each file as it lands. */
    Collected collect(ClusterTarget target, Path folder, Consumer<EvidenceItem> progress) {
        if (!target.present()) {
            return new Collected(List.of(), List.of());
        }
        Run run = new Run(target, folder, "", progress);
        run.gather();
        return new Collected(List.copyOf(run.items), List.copyOf(run.observations));
    }

    /**
     * Runs one more command and keeps its output as {@code <prefix>NN-<slug>.txt}: the way follow-up
     * evidence is collected. The namespace and context of {@code target} are not added here; the
     * caller has already decided the full command.
     */
    EvidenceItem collectOne(ClusterTarget target, Path folder, String prefix, int sequence, List<String> args) {
        Run run = new Run(target, folder, prefix, item -> {
        });
        run.sequence = sequence - 1;
        boolean logs = !args.isEmpty() && args.get(0).equals("logs");
        String slug = String.join("-", nameWords(args));
        run.record(logs ? EvidenceItem.Kind.LOGS : EvidenceItem.Kind.CLUSTER, slug, "Asked for after the triage "
                + "started", args, run.exec(args));
        return run.items.get(0);
    }

    /** The words that say what a command looks at: no flags, and none of the values that follow a flag. */
    static List<String> nameWords(List<String> args) {
        List<String> words = new ArrayList<>();
        for (int i = 0; i < args.size() && words.size() < 4; i++) {
            String arg = args.get(i);
            if (VALUE_FLAGS.contains(arg)) {
                i++;
            } else if (!arg.startsWith("-")) {
                words.add(arg);
            }
        }
        return words;
    }

    private static final java.util.Set<String> VALUE_FLAGS = java.util.Set.of("-n", "--namespace", "--context", "-o",
            "--output", "-c", "--container", "-l", "--selector", "--tail", "--since", "--sort-by", "--field-selector");

    private final class Run {
        final ClusterTarget target;
        final Path folder;
        final String prefix;
        final Consumer<EvidenceItem> progress;
        final List<EvidenceItem> items = new ArrayList<>();
        final List<String> observations = new ArrayList<>();
        /** pods to look at closely, with why each was picked */
        final Map<String, Pod> chosen = new LinkedHashMap<>();
        final Set<String> configMaps = new LinkedHashSet<>();
        List<Pod> all = List.of();
        int sequence;

        Run(ClusterTarget target, Path folder, String prefix, Consumer<EvidenceItem> progress) {
            this.target = target;
            this.folder = folder;
            this.prefix = prefix;
            this.progress = progress;
        }

        void gather() {
            run(EvidenceItem.Kind.CLUSTER, "pods", "Every pod in the namespace", List.of("get", "pods", "-o", "wide"));
            all = discover(null);
            long unhealthy = all.stream().filter(Pod::unhealthy).count();
            observations.add(all.size() + (all.size() == 1 ? " pod" : " pods") + " in namespace " + target.namespace()
                    + ", " + (unhealthy == 0 ? "none" : String.valueOf(unhealthy)) + " unhealthy.");

            List<String> workloads = target.workloads();
            int share = workloads.size() <= 1 ? limits.maxPods()
                    : Math.max(2, Math.min(limits.maxPods(), MAX_TOTAL_PODS / workloads.size()));
            for (String workload : workloads) {
                choose(workload(workload), share);
            }
            if (workloads.isEmpty()) {
                wholeNamespace();
            } else {
                otherUnhealthyPods();
            }
            chosen.values().forEach(this::podEvidence);
            configMaps.stream().limit(MAX_CONFIG_MAPS).forEach(name -> run(EvidenceItem.Kind.CLUSTER,
                    "configmap-" + name, "Config map " + name + ", which a workload above reads (credentials masked)",
                    List.of("get", "configmap", name, "-o", "yaml")));

            run(EvidenceItem.Kind.CLUSTER, "events-warnings", "Warning events in the namespace, oldest first",
                    List.of("get", "events", "--field-selector", "type!=Normal", "--sort-by=.lastTimestamp"));
            run(EvidenceItem.Kind.CLUSTER, "events", "All recent events in the namespace, oldest first",
                    List.of("get", "events", "--sort-by=.lastTimestamp"));
            run(EvidenceItem.Kind.CLUSTER, "workloads", "Deployments, stateful sets, daemon sets, replica sets and "
                    + "jobs in the namespace", List.of("get", "deployment,statefulset,daemonset,replicaset,job,cronjob",
                            "-o", "wide"));
            run(EvidenceItem.Kind.CLUSTER, "services-routes", "Services and their endpoints, routes, autoscalers, "
                    + "disruption budgets, network policies and config maps (names only)",
                    List.of("get", "service,endpoints,route,hpa,pdb,networkpolicy,configmap", "-o", "wide"));
            run(EvidenceItem.Kind.CLUSTER, "quotas", "Resource quotas and limit ranges of the namespace",
                    List.of("describe", "resourcequota,limitrange"));
            run(EvidenceItem.Kind.CLUSTER, "top-pods", "CPU and memory in use per container, when the cluster "
                    + "reports metrics", List.of("adm", "top", "pods", "--containers"));
        }

        // ── which pods ───────────────────────────────────────────────────────

        /** Finds what the user named and returns its pods. */
        List<Pod> workload(String named) {
            if (ClusterTarget.isSelector(named)) {
                List<Pod> matched = discover(named);
                observations.add(matched.isEmpty() ? "No pods match " + named + "."
                        : matched.size() + (matched.size() == 1 ? " pod matches " : " pods match ") + named + ".");
                return matched;
            }
            String kind = null;
            String name = named;
            int slash = named.indexOf('/');
            if (slash > 0) {
                kind = named.substring(0, slash).toLowerCase(Locale.ROOT);
                kind = KIND_ALIASES.getOrDefault(kind, kind);
                name = named.substring(slash + 1);
            }
            String wanted = name;
            if ("pod".equals(kind) || kind == null && all.stream().anyMatch(pod -> pod.name().equals(wanted))) {
                List<Pod> match = all.stream().filter(pod -> pod.name().equals(wanted)).toList();
                if (match.isEmpty()) {
                    observations.add("There is no pod named " + wanted + " in the namespace now (pods are replaced "
                            + "on every restart or rollout; the pods file lists the current ones).");
                }
                return match;
            }
            if (kind != null && !KINDS.contains(kind)) {
                observations.add("\"" + named + "\" was not looked at: the app knows deployment, statefulset, "
                        + "daemonset, deploymentconfig, job, cronjob and pod.");
                return List.of();
            }
            for (String candidate : kind == null ? GUESSED_KINDS : List.of(kind)) {
                List<String> args = List.of("get", candidate, wanted, "-o", "json");
                OcOutcome outcome = exec(args);
                if (outcome.kind() == OcOutcome.Kind.OK) {
                    record(EvidenceItem.Kind.CLUSTER, candidate + "-" + wanted, "The " + candidate + " " + wanted
                            + " as JSON (credentials masked)", args, outcome);
                    return resolved(candidate, wanted, json(outcome.text()));
                }
            }
            // nothing by that name: say so, and fall back to pods that carry the name
            List<Pod> byName = all.stream().filter(pod -> pod.name().startsWith(wanted + "-")).toList();
            observations.add("No " + (kind == null ? "deployment, stateful set, deployment config or daemon set"
                    : kind) + " named " + wanted + " was found in " + target.namespace() + "."
                    + (byName.isEmpty() ? " The pods file lists what runs there."
                            : " Used the " + byName.size() + " pod(s) whose name starts with it."));
            return byName;
        }

        List<Pod> resolved(String kind, String name, JsonNode definition) {
            run(EvidenceItem.Kind.CLUSTER, "describe-" + kind + "-" + name, "oc describe of the " + kind + " " + name,
                    List.of("describe", kind, name));
            if (WITH_ROLLOUT_HISTORY.contains(kind)) {
                run(EvidenceItem.Kind.CLUSTER, "rollout-history-" + name, "Rollout history of the " + kind + " " + name,
                        List.of("rollout", "history", kind + "/" + name));
            }
            if (limits.configMaps()) {
                Set<String> referenced = configMapsOf(definition);
                if (!referenced.isEmpty()) {
                    observations.add("The " + kind + " " + name + " reads config map"
                            + (referenced.size() == 1 ? " " : "s ") + String.join(", ", referenced) + ".");
                    configMaps.addAll(referenced);
                }
            }
            String selector = selectorOf(definition);
            if (selector.isEmpty()) {
                List<Pod> byName = all.stream().filter(pod -> pod.name().startsWith(name + "-")).toList();
                if (!"cronjob".equals(kind)) {
                    observations.add("The " + kind + " " + name + " has no simple label selector; used the "
                            + byName.size() + " pod(s) whose name starts with it.");
                }
                return byName;
            }
            List<Pod> matched = discover(selector);
            if (matched.isEmpty()) {
                observations.add("The " + kind + " " + name + " has no pods right now (selector " + selector + ").");
            }
            return matched;
        }

        void choose(List<Pod> pods, int limit) {
            pods.stream()
                    .sorted(Comparator.comparing(Pod::unhealthy).reversed().thenComparing(Pod::restarts,
                            Comparator.reverseOrder()))
                    .limit(limit)
                    .filter(pod -> chosen.size() < MAX_TOTAL_PODS)
                    .forEach(pod -> chosen.putIfAbsent(pod.name(), pod));
        }

        /** No workload was named: the unhealthy pods, or a few running ones when all look fine. */
        void wholeNamespace() {
            List<Pod> unhealthy = all.stream().filter(Pod::unhealthy).toList();
            if (!unhealthy.isEmpty()) {
                choose(unhealthy, limits.maxPods());
                return;
            }
            Map<String, Pod> onePerGroup = new LinkedHashMap<>();
            all.stream().filter(pod -> "Running".equals(pod.phase()))
                    .forEach(pod -> onePerGroup.putIfAbsent(pod.group(), pod));
            List<Pod> sample = onePerGroup.values().stream().limit(Math.min(HEALTHY_SAMPLE, limits.maxPods())).toList();
            if (!sample.isEmpty()) {
                observations.add("No pod looks unhealthy, so the logs of " + sample.size() + " running pod(s) were "
                        + "taken as a sample. Name the deployment to get all of its pods.");
                choose(sample, sample.size());
            }
        }

        /** A dependency in the same namespace that is down is often the real cause. */
        void otherUnhealthyPods() {
            List<Pod> others = all.stream().filter(Pod::unhealthy).filter(pod -> !chosen.containsKey(pod.name()))
                    .sorted(Comparator.comparing(Pod::restarts, Comparator.reverseOrder()))
                    .limit(OTHER_UNHEALTHY_PODS).toList();
            if (!others.isEmpty()) {
                observations.add("Also unhealthy in the namespace, though not what you named: "
                        + String.join(", ", others.stream().map(Pod::name).toList()) + ". Their logs are included.");
                others.forEach(pod -> chosen.putIfAbsent(pod.name(), pod));
            }
        }

        // ── what is collected per pod ────────────────────────────────────────

        void podEvidence(Pod pod) {
            observations.add(pod.summary() + ".");
            run(EvidenceItem.Kind.CLUSTER, "describe-pod-" + pod.name(), "oc describe of pod " + pod.summary(),
                    List.of("describe", "pod", pod.name()));
            for (Container container : pod.containers()) {
                // an init container that finished cleanly on a healthy pod says nothing
                if (container.init() && pod.ready() && container.restarts() == 0) {
                    continue;
                }
                String what = (container.init() ? "init container " : "container ") + container.name() + " of pod "
                        + pod.name();
                List<String> logs = new ArrayList<>(List.of("logs", pod.name(), "-c", container.name(), "--timestamps",
                        "--tail", String.valueOf(limits.tailLines())));
                if (target.since() != null) {
                    logs.addAll(List.of("--since", target.since()));
                }
                run(EvidenceItem.Kind.LOGS, "logs-" + pod.name() + "-" + container.name(), "Logs of " + what + " (last "
                        + limits.tailLines() + " lines" + (target.since() == null ? "" : " of the last " + target.since())
                        + ")", logs);
                if (container.restarts() > 0) {
                    run(EvidenceItem.Kind.LOGS, "logs-previous-" + pod.name() + "-" + container.name(),
                            "Logs of the previous run of " + what + ", which ended: the crash is usually here",
                            List.of("logs", pod.name(), "-c", container.name(), "--previous", "--timestamps", "--tail",
                                    String.valueOf(limits.tailLines())));
                }
            }
            if (pod.containers().isEmpty()) {
                observations.add(pod.name() + " has not started any container, so it has no logs; its description "
                        + "says why.");
            }
        }

        // ── running commands ─────────────────────────────────────────────────

        /** The pods of the namespace, or those matching {@code selector}. Not kept as a file. */
        List<Pod> discover(String selector) {
            List<String> args = new ArrayList<>(List.of("get", "pods", "--no-headers", "-o", POD_COLUMNS));
            if (selector != null) {
                args.addAll(List.of("-l", selector));
            }
            OcOutcome outcome = exec(args);
            if (outcome.kind() != OcOutcome.Kind.OK) {
                observations.add("The pods could not be listed" + (selector == null ? "" : " for " + selector) + ": "
                        + lastLine(outcome.text()));
                return List.of();
            }
            return parsePods(outcome.text());
        }

        OcOutcome run(EvidenceItem.Kind kind, String slug, String description, List<String> args) {
            OcOutcome outcome = exec(args);
            record(kind, slug, description, args, outcome);
            return outcome;
        }

        /** Runs one command in the target's namespace and context. Fails only when the login is gone. */
        OcOutcome exec(List<String> args) {
            OcOutcome outcome = cluster.runReadOnly(withTarget(args), limits.maxChars()).block(COMMAND_WAIT);
            if (outcome == null) {
                throw new IllegalStateException("oc gave no answer.");
            }
            if (outcome.text().contains(LOGIN_EXPIRED)) {
                throw new LoginExpiredException("Your oc login" + (target.context() == null ? ""
                        : " for " + target.context()) + " is missing or has expired. In Terminal, run oc login "
                        + "for that cluster, then try again.");
            }
            return new OcOutcome(outcome.kind(), outcome.commandLine(), redact.apply(outcome.text()));
        }

        void record(EvidenceItem.Kind kind, String slug, String description, List<String> args, OcOutcome outcome) {
            String name = String.format("%s%02d-%s.txt", prefix, ++sequence, slug.replaceAll("[^A-Za-z0-9._-]+", "_"));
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
        }

        List<String> withTarget(List<String> args) {
            List<String> full = new ArrayList<>(args);
            if (!prefix.isEmpty()) {
                return full;
            }
            full.addAll(List.of("-n", target.namespace()));
            if (target.context() != null) {
                full.addAll(List.of("--context", target.context()));
            }
            return full;
        }
    }

    // ── reading oc output ────────────────────────────────────────────────────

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

    /**
     * The label selector that finds a workload's pods: {@code spec.selector.matchLabels} for most
     * kinds, {@code spec.selector} itself for a deployment config, the pod template's labels otherwise.
     */
    static String selectorOf(JsonNode definition) {
        JsonNode selector = definition.path("spec").path("selector");
        JsonNode labels = selector.path("matchLabels");
        if (!labels.isObject() || labels.isEmpty()) {
            labels = selector.isObject() && !selector.has("matchLabels") && !selector.has("matchExpressions")
                    ? selector : definition.path("spec").path("template").path("metadata").path("labels");
        }
        StringJoiner joined = new StringJoiner(",");
        for (Iterator<Map.Entry<String, JsonNode>> it = labels.fields(); it.hasNext();) {
            Map.Entry<String, JsonNode> entry = it.next();
            if (entry.getValue().isValueNode()) {
                joined.add(entry.getKey() + "=" + entry.getValue().asText());
            }
        }
        return joined.toString();
    }

    /** The config maps a workload mounts or takes environment variables from. */
    static Set<String> configMapsOf(JsonNode definition) {
        Set<String> names = new LinkedHashSet<>();
        JsonNode pod = definition.path("spec").path("template").path("spec");
        if (pod.isMissingNode()) {
            // a cron job nests the pod one level deeper
            pod = definition.path("spec").path("jobTemplate").path("spec").path("template").path("spec");
        }
        for (JsonNode volume : pod.path("volumes")) {
            add(names, volume.path("configMap").path("name"));
            for (JsonNode source : volume.path("projected").path("sources")) {
                add(names, source.path("configMap").path("name"));
            }
        }
        for (String list : List.of("containers", "initContainers")) {
            for (JsonNode container : pod.path(list)) {
                for (JsonNode from : container.path("envFrom")) {
                    add(names, from.path("configMapRef").path("name"));
                }
                for (JsonNode env : container.path("env")) {
                    add(names, env.path("valueFrom").path("configMapKeyRef").path("name"));
                }
            }
        }
        return names;
    }

    private static void add(Set<String> names, JsonNode name) {
        // a name goes into a command, so only plain object names are taken
        if (name.isTextual() && name.asText().matches("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?")) {
            names.add(name.asText());
        }
    }

    static List<Pod> parsePods(String outcomeText) {
        List<Pod> pods = new ArrayList<>();
        for (String line : outcomeText.lines().toList()) {
            if (line.startsWith("$ ") || line.startsWith("[")) {
                continue;
            }
            String[] cells = line.trim().split("\\s+");
            if (cells.length != 9) {
                continue;
            }
            List<String> names = list(cells[2]);
            List<String> ready = list(cells[3]);
            List<String> restarts = list(cells[4]);
            List<String> initNames = list(cells[7]);
            List<String> initRestarts = list(cells[8]);
            List<Container> containers = new ArrayList<>();
            for (int i = 0; i < initNames.size(); i++) {
                containers.add(new Container(initNames.get(i), true, true, number(initRestarts, i)));
            }
            for (int i = 0; i < names.size(); i++) {
                containers.add(new Container(names.get(i), false, i < ready.size() && "true".equals(ready.get(i)),
                        number(restarts, i)));
            }
            pods.add(new Pod(cells[0], cells[1], List.copyOf(containers), String.join(", ", distinct(cells[5])),
                    String.join(", ", distinct(cells[6]))));
        }
        return pods;
    }

    private static List<String> list(String cell) {
        return "<none>".equals(cell) || cell.isEmpty() ? List.of() : List.of(cell.split(","));
    }

    private static List<String> distinct(String cell) {
        return list(cell).stream().filter(value -> !"<none>".equals(value)).distinct().toList();
    }

    private static int number(List<String> values, int index) {
        try {
            return index < values.size() ? Integer.parseInt(values.get(index)) : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String lastLine(String text) {
        List<String> lines = text.lines().filter(line -> !line.isBlank() && !line.startsWith("$ ")).toList();
        String line = lines.isEmpty() ? "no output" : lines.get(Math.min(lines.size() - 1, 0));
        return line.length() > 200 ? line.substring(0, 197) + "..." : line;
    }
}
