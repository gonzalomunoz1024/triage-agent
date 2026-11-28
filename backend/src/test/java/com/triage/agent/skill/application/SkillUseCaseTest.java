package com.triage.agent.skill.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.triage.agent.skill.domain.Skill;

class SkillUseCaseTest {

    private static Skill skill(String id, String source) {
        return new Skill(id, id, "", source, "steps of " + id + " from " + source);
    }

    @Test
    void aLaterSourceReplacesASkillWithTheSameIdAndKeepsItsPlace() {
        SkillUseCase useCase = new SkillUseCase(List.of(
                () -> List.of(skill("triage", Skill.BUILT_IN), skill("what-changed", Skill.BUILT_IN)),
                () -> List.of(skill("team/certs", "team"), skill("triage", Skill.YOURS))));

        assertThat(useCase.list().block()).extracting(Skill::id, Skill::source).containsExactly(
                org.assertj.core.groups.Tuple.tuple("triage", Skill.YOURS),
                org.assertj.core.groups.Tuple.tuple("what-changed", Skill.BUILT_IN),
                org.assertj.core.groups.Tuple.tuple("team/certs", "team"));
    }

    @Test
    void aSourceThatFailsDoesNotTakeTheOthersWithIt() {
        SkillUseCase useCase = new SkillUseCase(List.of(
                () -> {
                    throw new IllegalStateException("unreadable");
                },
                () -> List.of(skill("triage", Skill.YOURS))));

        assertThat(useCase.list().block()).extracting(Skill::id).containsExactly("triage");
    }

    @Test
    void findsSkillsInTheOrderAskedAndNamesTheOneThatIsNotThere() {
        SkillUseCase useCase = new SkillUseCase(List.of(() -> List.of(skill("a", Skill.BUILT_IN), skill("b", Skill.BUILT_IN))));

        assertThat(useCase.find(List.of("b", "a")).block()).extracting(Skill::id).containsExactly("b", "a");
        assertThatThrownBy(() -> useCase.find(List.of("a", "gone")).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("There is no skill named gone.");
    }
}
