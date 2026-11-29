package com.triage.agent.cluster.application;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.LoginCommand;
import com.triage.agent.cluster.domain.LoginResult;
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
    /** A browser sign-in waits for the person, and a firm's single sign-on can take a few steps. */
    static final Duration WEB_LOGIN_TIMEOUT = Duration.ofMinutes(3);
    static final Duration TOKEN_LOGIN_TIMEOUT = Duration.ofSeconds(30);
    static final int LOGIN_MESSAGE_CHARS = 600;

    private static final Pattern NOT_LOGGED_IN = Pattern.compile(
            "(?i)\\bunauthorized\\b|must be logged in|token (?:has |is )?expired|invalid[_ ]token|provide credentials");
    private static final Pattern NEEDS_QUOTING = Pattern.compile("[^A-Za-z0-9_@%+=:,./-]");

    private final OcCliPort oc;
    private final ObjectMapper mapper;
    private final Duration commandTimeout;
    private final int maxOutputChars;
    private final AtomicBoolean signingIn = new AtomicBoolean();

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
                        ? checkLogins(contexts, credentials(both.getT2()))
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

    /** For each context, the cluster and user it logs in with: contexts that share both share a login. */
    private Map<String, String> credentials(JsonNode config) {
        Map<String, String> credentials = new HashMap<>();
        for (JsonNode entry : config.path("contexts")) {
            JsonNode context = entry.path("context");
            credentials.put(entry.path("name").asText(""),
                    context.path("cluster").asText("") + "\n" + context.path("user").asText(""));
        }
        return credentials;
    }

    /**
     * Asks each cluster once whether the login works. {@code oc} keeps a context per project, so a
     * person with twenty contexts usually has three logins, and three questions are enough.
     */
    private Mono<List<ClusterContext>> checkLogins(List<ClusterContext> contexts, Map<String, String> credentials) {
        Map<String, ClusterContext> askWith = new LinkedHashMap<>();
        for (ClusterContext context : contexts) {
            String key = credentials.getOrDefault(context.name(), context.name());
            // the current context is the one whose answer matters most, so it does the asking
            if (!askWith.containsKey(key) || context.current()) {
                askWith.put(key, context);
            }
        }
        return Flux.fromIterable(askWith.entrySet())
                .flatMap(entry -> checkLogin(entry.getValue()).map(checked -> Map.entry(entry.getKey(), checked)),
                        LOGIN_CHECKS_AT_ONCE)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue)
                .map(answers -> contexts.stream().map(context -> {
                    ClusterContext answer = answers.get(credentials.getOrDefault(context.name(), context.name()));
                    return answer == null ? context : context.withLogin(answer.login(), answer.user());
                }).toList());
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

    // ── signing in ───────────────────────────────────────────────────────────

    @Override
    public Mono<LoginResult> login(String input) {
        return Mono.defer(() -> {
            LoginCommand command = LoginCommand.parse(input);
            if (oc.binary().isEmpty()) {
                return Mono.just(new LoginResult(false, command.server(),
                        "The oc command was not found on this Mac. Install the OpenShift CLI first."));
            }
            if (!signingIn.compareAndSet(false, true)) {
                return Mono.error(new IllegalStateException(
                        "Another sign-in is still going on. Finish it in your browser, or wait for it to give up."));
            }
            log.info("oc login command=[{}]", command.shown());
            return oc.run(command.args(), command.web() ? WEB_LOGIN_TIMEOUT : TOKEN_LOGIN_TIMEOUT)
                    .map(result -> toLoginResult(command, result))
                    .onErrorResume(error -> Mono.just(new LoginResult(false, command.server(),
                            "Could not start oc: " + error.getMessage())))
                    .doOnNext(result -> log.info("oc login {} server={}", result.ok() ? "OK" : "FAILED", command.server()))
                    .doFinally(signal -> signingIn.set(false));
        });
    }

    private LoginResult toLoginResult(LoginCommand command, OcResult result) {
        String said = OutputRedactor.redact((result.stdout().strip() + "\n" + result.stderr().strip()).strip());
        if (result.succeeded()) {
            // "Logged into ... as ..." is the line worth showing; the rest lists projects
            String line = said.lines().filter(candidate -> candidate.startsWith("Logged in")).findFirst()
                    .orElse("Signed in to " + command.server() + ".");
            return new LoginResult(true, command.server(), line);
        }
        String message;
        if (result.timedOut()) {
            message = command.web()
                    ? "No sign-in was finished within " + WEB_LOGIN_TIMEOUT.toMinutes() + " minutes. Try again, and "
                            + "complete the sign-in in the browser window that opens."
                    : "The cluster did not answer within " + TOKEN_LOGIN_TIMEOUT.toSeconds() + " seconds.";
        } else if (command.web() && said.contains("unknown flag: --web")) {
            message = "This oc is too old to sign in through the browser. Open the cluster's web console, choose "
                    + "\"Copy login command\", and paste that line here instead.";
        } else if (said.contains("x509") || said.toLowerCase(Locale.ROOT).contains("certificate")) {
            message = "oc does not trust this cluster's certificate, so it did not sign in. " + tail(said);
        } else if (NOT_LOGGED_IN.matcher(said).find()) {
            message = "The cluster refused the login. If you pasted a login command, its token may have expired: "
                    + "copy a fresh one. " + tail(said);
        } else {
            message = said.isEmpty() ? "oc login failed with exit code " + result.exitCode() + "." : tail(said);
        }
        return new LoginResult(false, command.server(), message);
    }

    private static String tail(String text) {
        String flat = text.strip();
        return flat.length() <= LOGIN_MESSAGE_CHARS ? flat : "…" + flat.substring(flat.length() - LOGIN_MESSAGE_CHARS);
    }

    // ── commands for an agent ────────────────────────────────────────────────

    @Override
    public Mono<OcOutcome> runReadOnly(List<String> args) {
        return runReadOnly(args, maxOutputChars);
    }

    @Override
    public Mono<OcOutcome> runReadOnly(List<String> args, int maxChars) {
        return run(args, maxChars, false);
    }

    @Override
    public Mono<OcOutcome> runQuietly(List<String> args, int maxChars) {
        return run(args, maxChars, true);
    }

    private Mono<OcOutcome> run(List<String> args, int maxChars, boolean quiet) {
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
                    .doOnNext(outcome -> {
                        if (quiet && outcome.kind() == OcOutcome.Kind.OK) {
                            log.debug("oc {} command=[{}]", outcome.kind(), line);
                        } else {
                            log.info("oc {} command=[{}]", outcome.kind(), line);
                        }
                    });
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
