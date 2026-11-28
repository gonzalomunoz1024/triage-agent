package com.triage.agent.bridge.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

class FindingsTest {

    @Test
    void readsAFullReport() {
        Findings findings = Findings.from(Map.of(
                "summary", "Drafts are not saved.",
                "rootCause", "saveDraft is called with the wrong key.",
                "locations", List.of(Map.of("file", "ui/src/store.ts", "line", 1042, "note", "wrong key")),
                "evidence", List.of("store.ts:1042 api.saveDraft(name)"),
                "fix", "Pass the draft id.",
                "confidence", 85,
                "notChecked", List.of("The server side")));

        assertThat(findings.summary()).isEqualTo("Drafts are not saved.");
        assertThat(findings.locations()).containsExactly(new Findings.Location("ui/src/store.ts", 1042, "wrong key"));
        assertThat(findings.evidence()).containsExactly("store.ts:1042 api.saveDraft(name)");
        assertThat(findings.confidence()).isEqualTo(85);
        assertThat(findings.notChecked()).containsExactly("The server side");
    }

    @Test
    void acceptsTheLooseFormsModelsSend() {
        Findings findings = Findings.from(Map.of(
                "summary", "Broken",
                "root_cause", "A typo",
                "locations", List.of("ui/src/store.ts:12 the typo", Map.of("path", "api/App.java:7"), "README.md"),
                "evidence", "one line",
                "confidence", "80%"));

        assertThat(findings.rootCause()).isEqualTo("A typo");
        assertThat(findings.locations()).containsExactly(
                new Findings.Location("ui/src/store.ts", 12, "the typo"),
                new Findings.Location("api/App.java", 7, ""),
                new Findings.Location("README.md", null, ""));
        assertThat(findings.evidence()).containsExactly("one line");
        assertThat(findings.confidence()).isEqualTo(80);
        assertThat(findings.fix()).isEmpty();
    }

    /**
     * A report about a cluster alone names no file. The page reads every list without asking
     * first, so each one is written out even when it is empty: a missing one left the page white.
     */
    @Test
    void aReportWithNothingToListStillCarriesItsLists() throws Exception {
        // the app's own setting: what is null is left out
        ObjectMapper mapper = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        Findings findings = Findings.from(Map.of(
                "summary", "The pod is restarting because it runs out of memory.",
                "rootCause", "The memory limit is 256Mi and the JVM needs more.",
                "confidence", 90));

        JsonNode written = mapper.readTree(mapper.writeValueAsString(new PromptEvent.Reported("c1", findings))).get("findings");

        for (String list : List.of("locations", "evidence", "notChecked")) {
            assertThat(written.get(list)).as(list).isNotNull();
            assertThat(written.get(list).isArray()).as(list).isTrue();
            assertThat(written.get(list)).as(list).isEmpty();
        }
    }

    @Test
    void aReportKeptBeforeTheListsWereAlwaysWrittenIsReadWithEmptyLists() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        Findings findings = mapper.readValue("{\"summary\":\"s\",\"rootCause\":\"r\",\"confidence\":70}", Findings.class);

        assertThat(findings.locations()).isEmpty();
        assertThat(findings.evidence()).isEmpty();
        assertThat(findings.notChecked()).isEmpty();
        assertThat(new Findings(null, null, null, null, null, 0, null).summary()).isEmpty();
    }

    @Test
    void confidenceIsKeptBetweenZeroAndAHundred() {
        assertThat(Findings.from(Map.of("summary", "s", "confidence", 250)).confidence()).isEqualTo(100);
        assertThat(Findings.from(Map.of("summary", "s", "confidence", -3)).confidence()).isZero();
        assertThat(Findings.from(Map.of("summary", "s", "confidence", 0.7)).confidence()).isEqualTo(70);
        assertThat(Findings.from(Map.of("summary", "s", "confidence", 1)).confidence()).isEqualTo(1);
    }

    @Test
    void refusesAReportWithoutAConclusionOrAConfidence() {
        assertThatThrownBy(() -> Findings.from(Map.of("confidence", 50)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("summary");
        assertThatThrownBy(() -> Findings.from(Map.of("summary", "s")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("confidence");
        assertThatThrownBy(() -> Findings.from(Map.of("summary", "s", "confidence", "high")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("number");
        assertThatThrownBy(() -> Findings.from(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
