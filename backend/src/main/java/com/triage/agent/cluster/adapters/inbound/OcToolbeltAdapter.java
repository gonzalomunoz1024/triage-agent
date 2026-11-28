package com.triage.agent.cluster.adapters.inbound;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;
import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.domain.OcPolicy;
import com.triage.agent.cluster.ports.inbound.ClusterInboundPort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;

/**
 * Offers the cluster slice to agents as one tool, {@code run_oc}. The agent writes the command;
 * this app decides whether it runs. From the cluster slice's side this is an inbound adapter,
 * from the bridge's side it is a toolbelt.
 */
@Component
@Order(1)
@RequiredArgsConstructor
public class OcToolbeltAdapter implements ToolbeltPort {

    public static final String ID = "oc";
    static final String RUN_OC = "run_oc";
    static final int MAX_CONTEXTS_LISTED = 12;

    private static final ToolDefinition TOOL = new ToolDefinition(
            RUN_OC,
            "Runs one read-only OpenShift CLI (oc) command against the user's cluster and returns its output. "
                    + "Allowed commands: " + OcPolicy.ALLOWED_SUMMARY + ". Commands that change anything, open a shell "
                    + "in a pod, stream, or read secret values are refused.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "args", Map.of(
                                    "type", "array",
                                    "items", Map.of("type", "string"),
                                    "description", "The arguments after \"oc\", one per item, for example "
                                            + "[\"get\",\"pods\",\"-n\",\"checkout\"] or "
                                            + "[\"logs\",\"checkout-7d9f8\",\"-n\",\"checkout\",\"--tail\",\"100\"]")),
                    "required", List.of("args")));

    private final ClusterInboundPort clusters;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String label() {
        return "OpenShift CLI, read-only";
    }

    @Override
    public String description() {
        return "The model can run read-only oc commands with your own oc login. Nothing that changes a cluster or "
                + "reveals a secret is allowed.";
    }

    @Override
    public List<ToolDefinition> tools() {
        return List.of(TOOL);
    }

    @Override
    public int maxToolRounds() {
        return 20;
    }

    @Override
    public Mono<String> instructions() {
        return clusters.status(false).map(OcToolbeltAdapter::instructionsFor);
    }

    static String instructionsFor(ClusterStatus status) {
        StringBuilder text = new StringBuilder("""
                You are helping triage a problem on OpenShift. You can look at the user's clusters with the run_oc \
                tool, which runs one oc command and returns its output.
                - Only read-only commands run (get, describe, logs, events, status, top, rollout status, rollout \
                history, auth can-i, api-resources, explain). Anything else is refused, so do not ask for it.
                - Secret values can never be read. Do not try.
                - Name the namespace with -n on every command, and choose a cluster with --context <name>.
                - If a command says the login is missing or expired, stop and tell the user to run oc login. Do not retry.
                - Gather evidence before you conclude: pod status, events, then logs (use --previous for a container \
                that restarted). Quote the lines your conclusion rests on.
                """);
        if (!status.ocAvailable()) {
            text.append("Note: oc is not installed on the user's machine, so commands will fail. Say so.\n");
        } else if (status.contexts().isEmpty()) {
            text.append("Note: the user is not logged in to any cluster. Ask them to run oc login in Terminal.\n");
        } else {
            text.append("Clusters the user has logins for (context names):\n");
            status.contexts().stream().limit(MAX_CONTEXTS_LISTED).forEach(context -> text.append("- ")
                    .append(context.name())
                    .append(context.namespace() == null ? "" : " (default namespace " + context.namespace() + ")")
                    .append(context.current() ? " [current]" : "")
                    .append('\n'));
            if (status.contexts().size() > MAX_CONTEXTS_LISTED) {
                text.append("- and ").append(status.contexts().size() - MAX_CONTEXTS_LISTED)
                        .append(" more: run oc config get-contexts to see them\n");
            }
        }
        return text.toString().strip();
    }

    @Override
    public Mono<ToolOutput> call(String name, Map<String, Object> input) {
        if (!RUN_OC.equals(name)) {
            return Mono.error(new IllegalArgumentException("Unknown tool: " + name));
        }
        return clusters.runReadOnly(readArgs(input)).map(outcome -> new ToolOutput(outcome.text(), outcomeOf(outcome)));
    }

    private static String outcomeOf(OcOutcome outcome) {
        return switch (outcome.kind()) {
            case OK -> ToolOutput.OK;
            case FAILED -> ToolOutput.FAILED;
            case BLOCKED -> ToolOutput.BLOCKED;
        };
    }

    /**
     * Models do not always follow the schema: accept a list, or one command string under
     * {@code args} or {@code command}. A string is split on spaces, honouring quotes; it never
     * reaches a shell.
     */
    static List<String> readArgs(Map<String, Object> input) {
        Object args = input == null ? null : input.get("args");
        if (args == null && input != null) {
            args = input.get("command");
        }
        if (args instanceof List<?> list) {
            return list.stream().map(item -> item == null ? "" : String.valueOf(item)).collect(Collectors.toList());
        }
        if (args instanceof String text) {
            return splitCommand(text);
        }
        return List.of();
    }

    static List<String> splitCommand(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inToken = false;
        char quote = 0;
        for (char c : text.toCharArray()) {
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
                inToken = true;
            } else if (Character.isWhitespace(c)) {
                if (inToken) {
                    parts.add(current.toString());
                    current.setLength(0);
                    inToken = false;
                }
            } else {
                current.append(c);
                inToken = true;
            }
        }
        if (inToken) {
            parts.add(current.toString());
        }
        return parts;
    }
}
