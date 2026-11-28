package com.triage.agent.cluster.application;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.domain.OcPolicy;
import com.triage.agent.cluster.domain.OcResult;
import com.triage.agent.shared.OutputRedactor;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;
import com.triage.agent.cluster.ports.outbound.OcCliPort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Read-only access to the user's OpenShift clusters through their own {@code oc} login.
 * Every command an agent asks for passes {@link OcPolicy} first, and every output passes
 * {@link OutputRedactor} before the agent sees it. Each command is written to the app log.
 */
@Slf4j
@Service
public class ClusterUseCase implements ClusterInboundPort {

    static final Duration STATUS_TIMEOUT = Duration.ofSeconds(8);
    static final int LOGIN_CHECKS_AT_ONCE = 4;

    private static final Pattern NOT_LOGGED_IN = Pattern.compile(
            "(?i)\\bunauthorized\\b|must be logged in|token (?:has |is )?expired|invalid[_ ]token|provide credentials");
    private static final Pattern NEEDS_QUOTING = Pattern.compile("[^A-Za-z0-9_@%+=:,./-]");

    private final OcCliPort oc;
    private final ObjectMapper mapper;
    private final Duration commandTimeout;
    private final int maxOutputChars;

    public ClusterUseCase(OcCliPort oc, ObjectMapper mapper,
            @Value("${triage.oc.timeout-seconds:30}") int timeoutSeconds,
            @Value("${triage.oc.max-output-chars:20000}") int maxOutputChars) {
        this.oc = oc;
        this.mapper = mapper;
        this.commandTimeout = Duration.ofSeconds(Math.max(1, timeoutSeconds));
        this.maxOutputChars = Math.max(1000, maxOutputChars);
    }

    // ── status ───────────────────────────────────────────────────────────────

    @Override
    public Mono<ClusterStatus> status(boolean checkLogins) {
        return Mono.defer(() -> {
            String binary = oc.binary().orElse(null);
            if (binary == null) {
                return Mono.just(ClusterStatus.missing(
                        "The oc command was not found on this Mac. Install the OpenShift CLI, then reload this page."));
            }
            Mono<String> version = oc.run(List.of("version", "--client", "-o", "json"), STATUS_TIMEOUT)
                    .map(this::parseVersion)
                    .onErrorReturn("");
            // tokens in this output are masked by oc itself; only names and servers are read from it
            Mono<JsonNode> config = oc.run(List.of("config", "view", "-o", "json"), STATUS_TIMEOUT)
                    .map(result -> readJson(result.stdout()))
                    .onErrorReturn(mapper.createObjectNode());

            return Mono.zip(version, config).flatMap(both -> {
                String current = both.getT2().path("current-context").asText("");
                List<ClusterContext> contexts = parseContexts(both.getT2(), current);
                Mono<List<ClusterContext>> checked = checkLogins
                        ? Flux.fromIterable(contexts).flatMapSequential(this::checkLogin, LOGIN_CHECKS_AT_ONCE).collectList()
                        : Mono.just(contexts);
                String problem = contexts.isEmpty()
                        ? "No cluster logins were found. In Terminal, run: oc login --server=https://api.<cluster>:6443"
                        : null;
                return checked.map(list -> new ClusterStatus(true, binary, emptyToNull(both.getT1()),
                        emptyToNull(current), list, problem));
            });
        });
    }

    private String parseVersion(OcResult result) {
        JsonNode node = readJson(result.stdout());
        String release = node.path("releaseClientVersion").asText("");
        if (!release.isEmpty()) {
            return release;
        }
        String git = node.path("clientVersion").path("gitVersion").asText("");
        if (!git.isEmpty()) {
            return git;
        }
        String firstLine = result.stdout().strip().lines().findFirst().orElse("");
        return firstLine.replaceFirst("(?i)^client version:\\s*", "");
    }

    private List<ClusterContext> parseContexts(JsonNode config, String current) {
        Map<String, String> servers = new HashMap<>();
        for (JsonNode cluster : config.path("clusters")) {
            servers.put(cluster.path("name").asText(), cluster.path("cluster").path("server").asText(""));
        }
        List<ClusterContext> contexts = new ArrayList<>();
        for (JsonNode entry : config.path("contexts")) {
            String name = entry.path("name").asText("");
            if (name.isEmpty()) {
                continue;
            }
            JsonNode context = entry.path("context");
            contexts.add(new ClusterContext(name,
                    emptyToNull(servers.getOrDefault(context.path("cluster").asText(), "")),
                    emptyToNull(context.path("namespace").asText("")),
                    name.equals(current), ClusterContext.LOGIN_UNKNOWN, null));
        }
        return contexts;
    }

    private Mono<ClusterContext> checkLogin(ClusterContext context) {
        return oc.run(List.of("whoami", "--context", context.name(), "--request-timeout=5s"), STATUS_TIMEOUT)
                .map(result -> {
                    if (result.succeeded()) {
                        return context.withLogin(ClusterContext.LOGIN_OK, emptyToNull(result.stdout().strip()));
                    }
                    boolean expired = NOT_LOGGED_IN.matcher(result.stderr()).find();
                    return context.withLogin(expired ? ClusterContext.LOGIN_EXPIRED : ClusterContext.LOGIN_UNREACHABLE,
                            null);
                })
                .onErrorReturn(context);
    }

    private JsonNode readJson(String text) {
        try {
            JsonNode node = mapper.readTree(text);
            return node == null ? mapper.createObjectNode() : node;
        } catch (Exception e) {
            return mapper.createObjectNode();
        }
    }

    // ── commands for an agent ────────────────────────────────────────────────

    @Override
    public Mono<OcOutcome> runReadOnly(List<String> args) {
        return runReadOnly(args, maxOutputChars);
    }

    @Override
    public Mono<OcOutcome> runReadOnly(List<String> args, int maxChars) {
        int keep = Math.max(1000, maxChars);
        return Mono.defer(() -> {
            OcPolicy.Decision decision = OcPolicy.check(args);
            if (decision instanceof OcPolicy.Denied denied) {
                String asked = commandLine(args == null ? List.of() : args);
                log.info("oc blocked command=[{}] reason=[{}]", asked, denied.reason());
                return Mono.just(new OcOutcome(OcOutcome.Kind.BLOCKED, asked,
                        "BLOCKED: " + denied.reason() + "\nNothing was run."));
            }
            List<String> allowed = ((OcPolicy.Allowed) decision).args();
            String line = commandLine(allowed);
            if (oc.binary().isEmpty()) {
                return Mono.just(new OcOutcome(OcOutcome.Kind.FAILED, line,
                        "The oc command is not installed on this machine, so nothing can be run. Tell the user."));
            }
            return oc.run(allowed, commandTimeout)
                    .map(result -> toOutcome(line, allowed, result, keep))
                    .onErrorResume(error -> Mono.just(new OcOutcome(OcOutcome.Kind.FAILED, line,
                            "$ " + line + "\nCould not start oc: " + error.getMessage())))
                    .doOnNext(outcome -> log.info("oc {} command=[{}]", outcome.kind(), line));
        });
    }

    private OcOutcome toOutcome(String line, List<String> args, OcResult result, int keep) {
        String stdout = OutputRedactor.redact(result.stdout().strip());
        String stderr = OutputRedactor.redact(result.stderr().strip());
        String body = stdout.isEmpty() ? stderr : stderr.isEmpty() ? stdout : stdout + "\n" + stderr;
        if (body.isEmpty()) {
            body = "(no output)";
        }
        // the end of a log matters most; for everything else the start does
        body = limit(body, args.get(0).equals("logs"), keep);

        StringBuilder text = new StringBuilder("$ ").append(line).append('\n').append(body);
        if (result.timedOut()) {
            text.append("\n[stopped: no result after ").append(commandTimeout.toSeconds()).append(" seconds]");
            return new OcOutcome(OcOutcome.Kind.FAILED, line, text.toString());
        }
        if (result.truncated()) {
            text.append("\n[stopped: the command produced too much output. Narrow it with -n, -l, --tail or a resource name.]");
            return new OcOutcome(OcOutcome.Kind.OK, line, text.toString());
        }
        if (!result.succeeded()) {
            text.append("\n[exit code ").append(result.exitCode()).append(']');
            if (NOT_LOGGED_IN.matcher(result.stderr()).find()) {
                text.append("\nThe login for this cluster is missing or has expired. Do not retry. "
                        + "Ask the user to run \"oc login\" for this cluster in Terminal.");
            }
            return new OcOutcome(OcOutcome.Kind.FAILED, line, text.toString());
        }
        return new OcOutcome(OcOutcome.Kind.OK, line, text.toString());
    }

    private static String limit(String body, boolean keepEnd, int maxOutputChars) {
        if (body.length() <= maxOutputChars) {
            return body;
        }
        int total = body.length();
        if (keepEnd) {
            return "[output cut: showing the last " + maxOutputChars + " of " + total + " characters]\n"
                    + body.substring(total - maxOutputChars);
        }
        return body.substring(0, maxOutputChars) + "\n[output cut: showing the first " + maxOutputChars + " of " + total
                + " characters. Narrow the command to see the rest.]";
    }

    /** The command as a person would type it, for the log and the screen. */
    static String commandLine(List<String> args) {
        StringBuilder line = new StringBuilder("oc");
        boolean first = true;
        for (String arg : args) {
            boolean programName = first && ("oc".equals(arg) || "kubectl".equals(arg));
            first = false;
            if (arg == null || programName) {
                continue;
            }
            line.append(' ');
            if (arg.isEmpty() || NEEDS_QUOTING.matcher(arg).find()) {
                line.append('\'').append(arg.replace("'", "'\\''")).append('\'');
            } else {
                line.append(arg);
            }
        }
        return line.toString();
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
