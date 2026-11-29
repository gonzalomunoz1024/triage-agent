package com.triage.agent.cluster.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Decides whether an {@code oc} command asked for by an agent may run.
 *
 * <p>It is an allowlist, not a denylist: a verb, sub-command or flag that is not named here is
 * refused. Everything allowed only reads from the cluster, never streams, never reads a local
 * file, never prints a credential, and never changes the user's kubeconfig. The command is run
 * without a shell, so shell syntax in an argument has no meaning.
 */
public final class OcPolicy {

    public sealed interface Decision permits Allowed, Denied {
    }

    /** The command may run with exactly these arguments (defaults already added). */
    public record Allowed(List<String> args) implements Decision {
    }

    /** {@code reason} is written for the model, so it can choose a different command. */
    public record Denied(String reason) implements Decision {
    }

    static final int MAX_ARGS = 40;
    static final int MAX_ARG_CHARS = 400;
    static final int DEFAULT_TAIL = 200;
    static final int MAX_TAIL = 2000;
    public static final String REQUEST_TIMEOUT = "--request-timeout=20s";

    public static final String ALLOWED_SUMMARY = "get, describe, logs, events, status, top, adm top, rollout status, "
            + "rollout history, auth can-i, api-resources, api-versions, explain, version, whoami, projects, "
            + "config get-contexts, config current-context";

    private static final Set<String> VERBS = Set.of("get", "describe", "logs", "events", "status", "top",
            "version", "whoami", "api-resources", "api-versions", "explain", "projects", "project", "cluster-info");

    /** Verbs that are only allowed with one of these sub-commands. */
    private static final Map<String, Set<String>> SUB_COMMANDS = Map.of(
            "adm", Set.of("top"),
            "auth", Set.of("can-i", "whoami"),
            "rollout", Set.of("status", "history"),
            "config", Set.of("get-contexts", "current-context", "get-clusters"));

    private static final Set<String> VALUE_FLAGS = Set.of(
            "-n", "--namespace", "--context", "-o", "--output", "-l", "--selector", "--field-selector",
            "--sort-by", "-c", "--container", "--tail", "--since", "--since-time", "--limit-bytes",
            "--max-log-requests", "--request-timeout", "--chunk-size", "-L", "--label-columns", "--for",
            "--types", "--revision", "--api-group", "--verbs", "--api-version", "--subresource");

    private static final Set<String> BOOLEAN_FLAGS = Set.of(
            "-A", "--all-namespaces", "--show-labels", "--no-headers", "--show-kind", "--ignore-not-found",
            "--show-managed-fields", "-p", "--previous", "--timestamps", "--all-containers", "--prefix",
            "--ignore-errors", "--containers", "--sum", "--recursive", "--client", "--show-events", "-h",
            "--help", "--list", "--suggest", "--show-server", "--show-context", "--show-console",
            "--namespaced", "--cached", "-q", "--quiet");

    private static final Set<String> STREAMING_FLAGS = Set.of("-w", "--watch", "--watch-only", "-f", "--follow");

    private static final Set<String> OUTPUT_FORMATS = Set.of("wide", "yaml", "json", "name");
    private static final List<String> OUTPUT_PREFIXES = List.of("jsonpath=", "jsonpath-as-json=", "custom-columns=",
            "go-template=");
    /** Output formats that show a listing only, so they are safe on resources that hold credentials. */
    private static final Set<String> LISTING_FORMATS = Set.of("wide", "name");

    /** Verbs, resource kinds and object names: nothing a shell would treat specially. */
    private static final Pattern POSITIONAL = Pattern.compile("[A-Za-z0-9*/._][A-Za-z0-9._:/,@*+=~-]*");

    private OcPolicy() {
    }

    /**
     * Whether an allowed command can start with this word, as {@code get} and {@code rollout} do.
     * It tells a command somebody wrote without {@code oc} in front from the name of another program.
     */
    public static boolean startsCommand(String word) {
        return word != null && (VERBS.contains(word) || SUB_COMMANDS.containsKey(word));
    }

    public static Decision check(List<String> requested) {
        if (requested == null) {
            return new Denied("No command was given.");
        }
        List<String> args = new ArrayList<>(requested);
        if (!args.isEmpty() && (args.get(0).equals("oc") || args.get(0).equals("kubectl"))) {
            args.remove(0);
        }
        if (args.isEmpty()) {
            return new Denied("No command was given. Pass the arguments after \"oc\", for example [\"get\",\"pods\"].");
        }
        if (args.size() > MAX_ARGS) {
            return new Denied("Too many arguments (" + args.size() + "). The limit is " + MAX_ARGS + ".");
        }
        for (String arg : args) {
            if (arg == null || arg.isEmpty()) {
                return new Denied("Empty arguments are not allowed.");
            }
            if (arg.length() > MAX_ARG_CHARS) {
                return new Denied("An argument is longer than " + MAX_ARG_CHARS + " characters.");
            }
            if (arg.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
                return new Denied("Arguments must not contain control characters or line breaks.");
            }
        }

        List<String> positionals = new ArrayList<>();
        List<String> flags = new ArrayList<>();
        String output = null;
        String tail = null;
        boolean watchGiven = false;
        boolean requestTimeoutGiven = false;

        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg.equals("--") || arg.equals("-")) {
                return new Denied("\"" + arg + "\" is not allowed: commands cannot run programs in a pod or read standard input.");
            }
            if (!arg.startsWith("-")) {
                if (!POSITIONAL.matcher(arg).matches()) {
                    return new Denied("\"" + arg + "\" is not a resource or a name. Pipes, &&, redirects and other "
                            + "shell syntax are not supported: send one oc command per call.");
                }
                positionals.add(arg);
                continue;
            }

            String name = arg;
            String value = null;
            int equals = arg.indexOf('=');
            if (arg.startsWith("--")) {
                if (equals > 0) {
                    name = arg.substring(0, equals);
                    value = arg.substring(equals + 1);
                }
            } else if (arg.length() > 2) {
                // attached short form: -owide, -o=json, -ndemo
                name = arg.substring(0, 2);
                value = arg.substring(2);
                if (value.startsWith("=")) {
                    value = value.substring(1);
                }
            }

            if (STREAMING_FLAGS.contains(name)) {
                boolean off = "false".equals(value) && (name.equals("--watch") || name.equals("-w"));
                if (!off) {
                    return new Denied(name + " is not allowed: commands cannot stream or read local files. "
                            + "For logs use --tail or --since; to see changes, run the command again.");
                }
                watchGiven = true;
                flags.add("--watch=false");
                continue;
            }
            if (BOOLEAN_FLAGS.contains(name)) {
                if (value != null && !arg.startsWith("--")) {
                    return new Denied("Write short flags separately, for example \"-A\" then \"-o\", \"wide\".");
                }
                if (value != null && !value.equals("true") && !value.equals("false")) {
                    return new Denied(name + " takes no value other than true or false.");
                }
                flags.add(value == null ? name : name + "=" + value);
                continue;
            }
            if (!VALUE_FLAGS.contains(name)) {
                return new Denied("The flag " + name + " is not allowed. Allowed flags select or format what is read, "
                        + "for example -n, --context, -l, -o, --tail, --since, --previous, -A.");
            }
            if (value == null) {
                if (i + 1 >= args.size()) {
                    return new Denied("The flag " + name + " needs a value.");
                }
                value = args.get(++i);
            }
            if (value.isEmpty()) {
                return new Denied("The flag " + name + " needs a value.");
            }
            switch (name) {
                case "-o", "--output" -> {
                    if (!isAllowedOutput(value)) {
                        return new Denied("The output format \"" + value + "\" is not allowed. Use wide, yaml, json, "
                                + "name, jsonpath=..., custom-columns=... or go-template=...");
                    }
                    output = value;
                }
                case "--tail" -> tail = value;
                case "--request-timeout" -> requestTimeoutGiven = true;
                default -> {
                }
            }
            if (!name.equals("--tail")) {
                flags.add(name);
                flags.add(value);
            }
        }

        if (positionals.isEmpty()) {
            return new Denied("No oc command was given. Allowed commands: " + ALLOWED_SUMMARY + ".");
        }
        String verb = positionals.get(0);
        List<String> command = new ArrayList<>();
        command.add(verb);
        List<String> rest;
        if (SUB_COMMANDS.containsKey(verb)) {
            String sub = positionals.size() > 1 ? positionals.get(1) : null;
            if (sub == null || !SUB_COMMANDS.get(verb).contains(sub)) {
                return new Denied("\"oc " + verb + (sub == null ? "" : " " + sub) + "\" is not allowed. With \"" + verb
                        + "\" only these are allowed: " + String.join(", ", SUB_COMMANDS.get(verb).stream().sorted().toList())
                        + ".");
            }
            command.add(sub);
            rest = positionals.subList(2, positionals.size());
        } else if (VERBS.contains(verb)) {
            rest = positionals.subList(1, positionals.size());
        } else {
            return new Denied("\"oc " + verb + "\" is not allowed. Triage Agent only runs read-only commands: "
                    + ALLOWED_SUMMARY + ".");
        }

        if (verb.equals("project") && !rest.isEmpty()) {
            return new Denied("Switching project would change the user's kubeconfig. Pass -n <namespace> on each command instead.");
        }
        if (verb.equals("cluster-info") && !rest.isEmpty()) {
            return new Denied("\"oc cluster-info " + rest.get(0) + "\" is not allowed. Use plain \"oc cluster-info\".");
        }
        if (verb.equals("get") && output != null && !LISTING_FORMATS.contains(output) && readsCredentials(rest)) {
            return new Denied("Reading the contents of secrets or tokens is not allowed. You can list them "
                    + "(oc get secrets) or use \"oc describe secret <name>\", which shows key names and sizes only.");
        }

        List<String> allowed = new ArrayList<>(command);
        allowed.addAll(rest);
        allowed.addAll(flags);
        if (verb.equals("logs")) {
            allowed.add("--tail=" + boundedTail(tail));
        } else if (tail != null) {
            allowed.add("--tail=" + tail);
        }
        if (verb.equals("rollout") && command.get(1).equals("status") && !watchGiven) {
            allowed.add("--watch=false");
        }
        if (!requestTimeoutGiven) {
            allowed.add(REQUEST_TIMEOUT);
        }
        return new Allowed(List.copyOf(allowed));
    }

    private static boolean isAllowedOutput(String value) {
        return OUTPUT_FORMATS.contains(value) || OUTPUT_PREFIXES.stream().anyMatch(value::startsWith);
    }

    /** Logs are bounded so one command cannot pull a whole day of output. */
    private static int boundedTail(String tail) {
        if (tail == null) {
            return DEFAULT_TAIL;
        }
        try {
            int lines = Integer.parseInt(tail.trim());
            return lines < 0 || lines > MAX_TAIL ? MAX_TAIL : lines;
        } catch (NumberFormatException e) {
            return DEFAULT_TAIL;
        }
    }

    /**
     * True when the resources named after {@code get} include a kind whose objects hold
     * credentials: {@code secrets,pods}, {@code secret/db}, {@code secrets.v1.}, token kinds.
     */
    private static boolean readsCredentials(List<String> resourceArgs) {
        if (resourceArgs.isEmpty()) {
            return false;
        }
        List<String> kinds = new ArrayList<>();
        if (resourceArgs.get(0).contains("/")) {
            for (String arg : resourceArgs) {
                kinds.add(arg.substring(0, Math.max(0, arg.indexOf('/'))));
            }
        } else {
            kinds.addAll(List.of(resourceArgs.get(0).split(",")));
        }
        for (String kind : kinds) {
            String base = kind.toLowerCase(Locale.ROOT);
            int dot = base.indexOf('.');
            if (dot >= 0) {
                base = base.substring(0, dot);
            }
            if (base.equals("secret") || base.equals("secrets") || base.contains("token")) {
                return true;
            }
        }
        return false;
    }
}
