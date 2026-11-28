package com.triage.agent.bridge.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class StructuredAnswerTest {

    @Test
    void parsesPlainJson() {
        StructuredAnswer answer = StructuredAnswer.parse("{\"diagnosis\": \"pricing-service is down\", \"confidence\": 80}");

        assertThat(answer).isEqualTo(new StructuredAnswer("pricing-service is down", 80));
    }

    @Test
    void toleratesCodeFencesAndSurroundingProse() {
        String reply = """
                Here is my answer:
                ```json
                {"diagnosis": " Connection refused to pricing-service ", "confidence": 72.6}
                ```
                Let me know if you need more.""";

        assertThat(StructuredAnswer.parse(reply))
                .isEqualTo(new StructuredAnswer("Connection refused to pricing-service", 73));
    }

    @Test
    void rejectsRepliesWithoutJson() {
        assertThatThrownBy(() -> StructuredAnswer.parse("The pod is crashing."))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no JSON object");
        assertThatThrownBy(() -> StructuredAnswer.parse("  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");
        assertThatThrownBy(() -> StructuredAnswer.parse("{diagnosis: oops}"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not valid JSON");
    }

    @Test
    void rejectsMissingOrWrongFields() {
        assertThatThrownBy(() -> StructuredAnswer.parse("{\"confidence\": 50}"))
                .hasMessageContaining("diagnosis");
        assertThatThrownBy(() -> StructuredAnswer.parse("{\"diagnosis\": \"x\", \"confidence\": \"high\"}"))
                .hasMessageContaining("numeric");
        assertThatThrownBy(() -> StructuredAnswer.parse("{\"diagnosis\": \"x\", \"confidence\": 140}"))
                .hasMessageContaining("between 0 and 100");
    }
}
