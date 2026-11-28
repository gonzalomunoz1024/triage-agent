package com.triage.agent.bridge.adapters.outbound;

import java.util.List;
import java.util.Map;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;

import reactor.core.publisher.Mono;

/**
 * The sample toolbelt: one {@code get_pod_logs} tool that returns a fixed sample log. No cluster
 * is contacted. It exists to prove that Copilot can call a tool served by this app.
 */
@Component
@Order(3)
public class MockToolbeltAdapter implements ToolbeltPort {

    public static final String ID = "sample";

    static final String GET_POD_LOGS = "get_pod_logs";

    private static final ToolDefinition POD_LOGS = new ToolDefinition(
            GET_POD_LOGS,
            "Returns the most recent log lines of a pod in an OpenShift namespace.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "namespace", Map.of("type", "string", "description", "OpenShift namespace"),
                            "pod", Map.of("type", "string", "description", "Pod name"),
                            "tailLines", Map.of("type", "integer", "description", "How many lines to return")),
                    "required", List.of("namespace", "pod")));

    private static final String SAMPLE_LOG = """
            # sample data from the Triage Agent mock toolbelt: no cluster was contacted
            # namespace=%s pod=%s
            10:41:07.512 INFO  [main] CheckoutApplication - Starting CheckoutApplication v2.14.0
            10:41:09.801 INFO  [main] PricingClient - Using pricing-service at http://pricing-service:8080
            10:41:12.094 WARN  [http-1] PricingClient - Retry 1/3 calling pricing-service: Connection refused
            10:41:14.110 WARN  [http-1] PricingClient - Retry 2/3 calling pricing-service: Connection refused
            10:41:16.131 WARN  [http-1] PricingClient - Retry 3/3 calling pricing-service: Connection refused
            10:41:16.377 ERROR [http-1] CheckoutController - java.net.ConnectException: Connection refused: pricing-service/10.128.4.17:8080
            10:41:16.380 ERROR [health] ReadinessProbe - /actuator/health returned 503 (pricingClient DOWN)
            """;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String label() {
        return "Sample log tool";
    }

    @Override
    public String description() {
        return "One get_pod_logs tool that returns a fixed sample log. No cluster is contacted.";
    }

    @Override
    public List<ToolDefinition> tools() {
        return List.of(POD_LOGS);
    }

    /** Its log is made up, so it must never sit next to the tools that look at real things. */
    @Override
    public boolean inAll() {
        return false;
    }

    @Override
    public Mono<ToolOutput> call(String name, Map<String, Object> input) {
        if (!GET_POD_LOGS.equals(name)) {
            return Mono.error(new IllegalArgumentException("Unknown tool: " + name));
        }
        Object namespace = input.getOrDefault("namespace", "unknown");
        Object pod = input.getOrDefault("pod", "unknown");
        return Mono.just(ToolOutput.ok(SAMPLE_LOG.formatted(namespace, pod)));
    }
}
