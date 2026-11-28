package com.triage.agent.skill.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SkillTest {

    @Test
    void readsNameAndDescriptionFromTheFrontMatter() {
        Skill skill = Skill.parse("triage", Skill.BUILT_IN, """
                ---
                name: "Triage an OpenShift issue"
                description: Find why a workload is failing
                owner: someone
                ---

                1. Look at the pods.
                2. Read the logs.
                """);

        assertThat(skill).isEqualTo(new Skill("triage", "Triage an OpenShift issue", "Find why a workload is failing",
                Skill.BUILT_IN, "1. Look at the pods.\n2. Read the logs."));
    }

    @Test
    void aFileWithoutFrontMatterIsNamedByItsHeadingAndDescribedByItsFirstLine() {
        Skill skill = Skill.parse("team/check-certs", "team", "# Check certificates\r\n\r\nSee which certificates expire soon.\r\n\r\n1. List them.");

        assertThat(skill.name()).isEqualTo("Check certificates");
        assertThat(skill.description()).isEqualTo("See which certificates expire soon.");
        // the heading stays in what the model reads
        assertThat(skill.body()).startsWith("# Check certificates\n\nSee which");
        assertThat(skill.source()).isEqualTo("team");
    }

    @Test
    void aFileWithNothingToGoOnIsNamedByItsFileName() {
        assertThat(Skill.parse("team/what_changed-lately", "team", "1. Ask git.").name()).isEqualTo("What changed lately");
        assertThat(Skill.parse("x", Skill.YOURS, "").body()).isEmpty();
        assertThat(Skill.parse("x", Skill.YOURS, "---\nname: Only a name\n---").body()).isEmpty();
        assertThat(Skill.parse("x", Skill.YOURS, "---\nname: Never closed\nstill the front matter").name()).isEqualTo("Never closed");
    }

    @Test
    void cutsWhatIsTooLongToRideAlongWithAMessage() {
        Skill skill = Skill.parse("long", Skill.YOURS, "---\ndescription: " + "d".repeat(500) + "\n---\n" + "x".repeat(Skill.MAX_BODY_CHARS + 50));

        assertThat(skill.description()).hasSize(Skill.MAX_DESCRIPTION_CHARS).endsWith("…");
        assertThat(skill.body()).startsWith("x".repeat(100)).contains("The rest of this skill was cut")
                .hasSizeLessThan(Skill.MAX_BODY_CHARS + 200);
    }
}
