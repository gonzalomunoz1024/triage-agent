package com.triage.agent.bridge.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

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
