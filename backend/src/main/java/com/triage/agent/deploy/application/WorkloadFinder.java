package com.triage.agent.deploy.application;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import com.triage.agent.deploy.ports.outbound.HelmPort;

/**
 * Finds the names of the workloads (deployments, stateful sets, deployment configs, daemon sets) a
 * deploy repository's chart makes for one release. Rendering with helm is exact, so it is tried
 * first; without helm, or when the chart does not render here, the chart's templates are read and
 * the simple template expressions in each workload's {@code metadata.name} are worked out from the
 * values.
 */
final class WorkloadFinder {

    static final String CHART = "k8s-cd/charts";
    static final int MAX_TEMPLATE_FILES = 300;
    private static final long MAX_FILE_BYTES = 1024 * 1024;

    /** kind as it is written in a manifest, and how {@code oc} and the evidence collector name it */
    private static final Map<String, String> KINDS = Map.of(
            "Deployment", "deployment",
            "StatefulSet", "statefulset",
            "DeploymentConfig", "deploymentconfig",
            "DaemonSet", "daemonset");
    private static final Pattern NAME = Pattern.compile("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?");
    private static final Pattern KIND_LINE = Pattern.compile("^kind:\\s*[\"']?(\\w+)[\"']?\\s*$");
    private static final Pattern ACTION = Pattern.compile("\\{\\{-?\\s*(.*?)\\s*-?}}");
    private static final List<String> NAME_KEYS = List.of("fullnameOverride", "nameOverride", "name", "appName",
            "applicationName", "serviceName", "app.name", "deployment.name");

    record Found(List<String> workloads, String how) {
    }

    /**
     * What a template expression can refer to.
     *
     * @param helpers the named templates the chart defines, by name, with their bodies
     */
    record Context(Map<String, Object> values, String release, String chartName, Map<String, String> helpers) {

        Context(Map<String, Object> values, String release, String chartName) {
            this(values, release, chartName, Map.of());
        }
    }

    private static final Pattern DEFINE = Pattern.compile(
            "\\{\\{-?\\s*define\\s+\"([^\"]+)\"\\s*-?}}(.*?)\\{\\{-?\\s*end\\s*-?}}", Pattern.DOTALL);

    private final HelmPort helm;

    WorkloadFinder(HelmPort helm) {
        this.helm = helm;
    }

    /**
     * @param repository the deploy repository's checkout
     * @param valuesFile the release's values file, inside it
     * @param release    the release name, which charts often use as the workload name
     */
    Found find(Path repository, String valuesFile, String release) {
        Path chart = repository.resolve(CHART);
        Path values = repository.resolve(valuesFile);
        if (!Files.isDirectory(chart)) {
            return new Found(List.of(), "there is no chart under " + CHART);
        }
        Optional<String> rendered = helm.template(chart, values, release);
        if (rendered.isPresent()) {
            List<String> workloads = fromManifests(rendered.get());
            if (!workloads.isEmpty()) {
                return new Found(workloads, "rendered with helm template");
            }
        }
        Map<String, Object> merged = mergedValues(chart.resolve("values.yaml"), values);
        Context context = new Context(merged, release, chartName(chart), helpers(chart));
        List<String> workloads = fromTemplates(chart.resolve("templates"), context);
        if (!workloads.isEmpty()) {
            return new Found(workloads, "read from the chart's templates and " + valuesFile);
        }
        // the templates could not be followed: a name the values give, else the release name. The
        // cluster is asked whether it exists before anything is collected from it.
        String guess = nameFromValues(merged);
        if (guess != null) {
            return new Found(List.of(guess), "guessed from the name in " + valuesFile
                    + ", as the chart's templates could not be followed");
        }
        return NAME.matcher(release).matches()
                ? new Found(List.of(release), "guessed from the repository's name, as the chart's templates could "
                        + "not be followed")
                : new Found(List.of(), "no workload name could be found in the chart");
    }

    /** The named templates of the chart and its library charts, from its {@code .tpl} files. */
    static Map<String, String> helpers(Path chart) {
        Map<String, String> helpers = new LinkedHashMap<>();
        try (Stream<Path> files = Files.walk(chart, 6)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".tpl")).sorted()
                    .limit(MAX_TEMPLATE_FILES).toList()) {
                if (Files.size(file) > MAX_FILE_BYTES) {
                    continue;
                }
                Matcher define = DEFINE.matcher(Files.readString(file));
                while (define.find()) {
                    helpers.putIfAbsent(define.group(1), define.group(2).strip());
                }
            }
        } catch (IOException | RuntimeException e) {
            return helpers;
        }
        return helpers;
    }

    // ── rendered manifests ───────────────────────────────────────────────────

    static List<String> fromManifests(String manifests) {
        Set<String> found = new LinkedHashSet<>();
        for (Object document : yaml().loadAll(manifests)) {
            if (document instanceof Map<?, ?> manifest && manifest.get("kind") instanceof String kind
                    && KINDS.containsKey(kind) && manifest.get("metadata") instanceof Map<?, ?> metadata
                    && metadata.get("name") instanceof String name && NAME.matcher(name).matches()) {
                found.add(KINDS.get(kind) + "/" + name);
            }
        }
        return List.copyOf(found);
    }

    // ── reading the templates ────────────────────────────────────────────────

    static List<String> fromTemplates(Path templates, Context context) {
        if (!Files.isDirectory(templates)) {
            return List.of();
        }
        Set<String> found = new LinkedHashSet<>();
        try (Stream<Path> files = Files.walk(templates, 6)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".yaml") || path.toString().endsWith(".yml"))
                    .sorted().limit(MAX_TEMPLATE_FILES).toList()) {
                if (Files.size(file) > MAX_FILE_BYTES) {
                    continue;
                }
                for (String document : Files.readString(file).split("(?m)^---.*$")) {
                    workload(document, context).ifPresent(found::add);
                }
            }
        } catch (IOException | RuntimeException e) {
            return List.copyOf(found);
        }
        return List.copyOf(found);
    }

    /** The workload one template document makes, when it makes one and its name can be worked out. */
    static Optional<String> workload(String document, Context context) {
        String kind = null;
        String name = null;
        boolean inMetadata = false;
        for (String line : document.lines().toList()) {
            Matcher kindLine = KIND_LINE.matcher(line);
            if (kindLine.matches()) {
                kind = kindLine.group(1);
            } else if (line.startsWith("metadata:")) {
                inMetadata = true;
            } else if (inMetadata && name == null && line.matches("^\\s+name:.*")) {
                name = line.substring(line.indexOf(':') + 1).strip();
            } else if (!line.isBlank() && !Character.isWhitespace(line.charAt(0)) && !line.startsWith("{{")) {
                inMetadata = false;
            }
        }
        if (kind == null || !KINDS.containsKey(kind) || name == null) {
            return Optional.empty();
        }
        String resolved = evaluate(unquote(name), context, 0);
        return resolved != null && NAME.matcher(resolved).matches() ? Optional.of(KINDS.get(kind) + "/" + resolved)
                : Optional.empty();
    }

    /** Fills in each {@code {{ ... }}} of a name; null when one cannot be worked out. */
    static String evaluate(String text, Context context, int depth) {
        if (depth > 3) {
            return null;
        }
        Matcher action = ACTION.matcher(text);
        StringBuilder out = new StringBuilder();
        while (action.find()) {
            String value = pipeline(action.group(1), context, depth);
            if (value == null) {
                return null;
            }
            action.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        action.appendTail(out);
        return unquote(out.toString().strip());
    }

    private static String pipeline(String expression, Context context, int depth) {
        String[] stages = expression.split("\\|");
        String value = term(stages[0].strip(), context, depth);
        for (int i = 1; i < stages.length; i++) {
            List<String> words = words(stages[i].strip());
            if (words.isEmpty()) {
                continue;
            }
            String argument = words.size() > 1 ? words.get(1) : null;
            switch (words.get(0)) {
                case "default" -> {
                    if (value == null || value.isEmpty()) {
                        value = term(argument, context, depth);
                    }
                }
                case "trunc" -> {
                    if (value != null && argument != null && argument.matches("\\d+")) {
                        value = value.substring(0, Math.min(value.length(), Integer.parseInt(argument)));
                    }
                }
                case "trimSuffix" -> {
                    String suffix = unquote(argument);
                    if (value != null && suffix != null && value.endsWith(suffix)) {
                        value = value.substring(0, value.length() - suffix.length());
                    }
                }
                case "lower" -> value = value == null ? null : value.toLowerCase(Locale.ROOT);
                case "quote", "squote", "toString" -> {
                }
                // anything else may change the name in a way not followed here
                default -> value = null;
            }
        }
        return value;
    }

    /** One value: {@code .Values.a.b}, {@code .Release.Name}, {@code .Chart.Name}, a string, or a name helper. */
    private static String term(String term, Context context, int depth) {
        if (term == null) {
            return null;
        }
        List<String> words = words(term);
        if (words.isEmpty()) {
            return null;
        }
        String first = words.get(0);
        if (first.startsWith("\"") || first.startsWith("'")) {
            return unquote(first);
        }
        if (first.equals(".Release.Name") || first.equals("$.Release.Name")) {
            return context.release();
        }
        if (first.equals(".Chart.Name") || first.equals("$.Chart.Name")) {
            return context.chartName();
        }
        if (first.startsWith(".Values.") || first.startsWith("$.Values.")) {
            Object value = lookup(context.values(), first.substring(first.indexOf(".Values.") + ".Values.".length()));
            return value instanceof String || value instanceof Number ? String.valueOf(value) : null;
        }
        if ((first.equals("include") || first.equals("template")) && words.size() > 1) {
            String helper = unquote(words.get(1));
            if (helper == null) {
                return null;
            }
            String body = context.helpers().get(helper);
            String value = body == null ? null : evaluate(body, context, depth + 1);
            if (value != null && !value.contains("{{")) {
                return value;
            }
            // the helpers helm create writes, when the chart's own could not be followed
            if (helper.endsWith(".fullname")) {
                return fullname(context.values(), context.release(), context.chartName());
            }
            if (helper.endsWith(".name")) {
                Object name = lookup(context.values(), "nameOverride");
                return name instanceof String text && !text.isBlank() ? text : context.chartName();
            }
        }
        return null;
    }

    /** What the fullname helper of {@code helm create} makes. */
    static String fullname(Map<String, Object> values, String release, String chartName) {
        if (lookup(values, "fullnameOverride") instanceof String override && !override.isBlank()) {
            return override;
        }
        String name = lookup(values, "nameOverride") instanceof String text && !text.isBlank() ? text : chartName;
        if (name == null || release.contains(name)) {
            return release;
        }
        return release + "-" + name;
    }

    /** A guess when the templates cannot be followed: the name keys teams usually give a chart. */
    static String nameFromValues(Map<String, Object> values) {
        for (String key : NAME_KEYS) {
            if (lookup(values, key) instanceof String name && NAME.matcher(name).matches()) {
                return name;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static Object lookup(Map<String, Object> values, String path) {
        Object current = values;
        for (String key : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = ((Map<String, Object>) map).get(key);
        }
        return current;
    }

    private static List<String> words(String text) {
        List<String> words = new ArrayList<>();
        Matcher word = Pattern.compile("\"[^\"]*\"|'[^']*'|\\S+").matcher(text);
        while (word.find()) {
            words.add(word.group());
        }
        return words;
    }

    private static String unquote(String text) {
        if (text == null) {
            return null;
        }
        String stripped = text.strip();
        if (stripped.length() >= 2 && (stripped.startsWith("\"") && stripped.endsWith("\"")
                || stripped.startsWith("'") && stripped.endsWith("'"))) {
            return stripped.substring(1, stripped.length() - 1);
        }
        return stripped;
    }

    // ── values ───────────────────────────────────────────────────────────────

    /** The chart's own values with the release's on top, as helm merges them. */
    static Map<String, Object> mergedValues(Path base, Path release) {
        Map<String, Object> merged = new LinkedHashMap<>(load(base));
        merge(merged, load(release));
        return merged;
    }

    @SuppressWarnings("unchecked")
    private static void merge(Map<String, Object> into, Map<String, Object> from) {
        for (Map.Entry<String, Object> entry : from.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> nested && into.get(entry.getKey()) instanceof Map<?, ?> existing) {
                Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) existing);
                merge(copy, (Map<String, Object>) nested);
                into.put(entry.getKey(), copy);
            } else {
                into.put(entry.getKey(), entry.getValue());
            }
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> load(Path file) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > MAX_FILE_BYTES) {
                return Map.of();
            }
            Object loaded = yaml().load(Files.readString(file));
            return loaded instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }

    static String chartName(Path chart) {
        return load(chart.resolve("Chart.yaml")).get("name") instanceof String name ? name : null;
    }

    /** Plain data only: no tags that would make objects. */
    private static Yaml yaml() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(true);
        options.setMaxAliasesForCollections(50);
        return new Yaml(new SafeConstructor(options));
    }
}
