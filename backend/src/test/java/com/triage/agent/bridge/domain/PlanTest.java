package com.triage.agent.bridge.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class PlanTest {

    @Test
    void readsAPlanAsItIsAskedFor() {
        Plan plan = Plan.from(Map.of("steps", List.of(
                Map.of("step", "Read the pod's previous log", "status", "done"),
                Map.of("step", "Compare the config map with the values file", "status", "in_progress"),
                Map.of("step", "Check the pricing service", "status", "pending"),
                Map.of("step", "Look at the last deploy", "status", "skipped"))));

        assertThat(plan.steps()).containsExactly(
                new Plan.Step("Read the pod's previous log", Plan.DONE),
                new Plan.Step("Compare the config map with the values file", Plan.IN_PROGRESS),
                new Plan.Step("Check the pricing service", Plan.PENDING),
                new Plan.Step("Look at the last deploy", Plan.SKIPPED));
        assertThat(plan.settled()).isEqualTo(2);
    }

    @Test
    void acceptsTheLooseFormsModelsSend() {
        // other names for the list, the step and its state, and plain text for a step
        Plan plan = Plan.from(Map.of("todos", List.of(
                Map.of("content", "Read the logs", "state", "Completed"),
                Map.of("title", "Check the config", "status", "in-progress"),
                Map.of("text", "Ask about the deploy", "status", "cancelled"),
                Map.of("description", "Report", "status", "whatever"),
                "Write it up",
                Map.of("status", "done"),
                " ")));

        assertThat(plan.steps()).containsExactly(
                new Plan.Step("Read the logs", Plan.DONE),
                new Plan.Step("Check the config", Plan.IN_PROGRESS),
                new Plan.Step("Ask about the deploy", Plan.SKIPPED),
                new Plan.Step("Report", Plan.PENDING),
                new Plan.Step("Write it up", Plan.PENDING));
    }

    @Test
    void aPlanWrittenAsLinesIsReadLineByLine() {
        Plan plan = Plan.from(Map.of("plan", "- [x] Read the logs\n- [ ] Check the config\n3. Report\n\n* Close"));

        assertThat(plan.steps()).containsExactly(
                new Plan.Step("Read the logs", Plan.DONE),
                new Plan.Step("Check the config", Plan.PENDING),
                new Plan.Step("Report", Plan.PENDING),
                new Plan.Step("Close", Plan.PENDING));
    }

    @Test
    void aLongPlanAndALongStepAreCut() {
        List<Map<String, String>> many = IntStream.range(0, 40).mapToObj(index -> Map.of("step", "x".repeat(500), "status", "pending"))
                .toList();

        Plan plan = Plan.from(Map.of("steps", many));

        assertThat(plan.steps()).hasSize(Plan.MAX_STEPS);
        assertThat(plan.steps().get(0).text()).hasSize(Plan.MAX_TEXT_CHARS).endsWith("…");
    }

    @Test
    void aPlanWithoutStepsIsSentBackWithWhatIsMissing() {
        assertThatThrownBy(() -> Plan.from(Map.of())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("steps");
        assertThatThrownBy(() -> Plan.from(Map.of("steps", List.of()))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Plan.from(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
