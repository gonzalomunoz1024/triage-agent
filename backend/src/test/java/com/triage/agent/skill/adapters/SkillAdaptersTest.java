package com.triage.agent.skill.adapters;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.skill.adapters.inbound.SkillSelectionAdapter;
import com.triage.agent.skill.adapters.outbound.BuiltInSkillsAdapter;
import com.triage.agent.skill.adapters.outbound.FolderSkillsAdapter;
import com.triage.agent.skill.application.SkillUseCase;
import com.triage.agent.skill.domain.Skill;

class SkillAdaptersTest {

    @TempDir
    Path temp;

    @Test
    void theAppShipsWithItsThreeSkills() {
        List<Skill> skills = new BuiltInSkillsAdapter().load();

        assertThat(skills).extracting(Skill::id).containsExactly("reproduce-issue", "triage-openshift-issue", "what-changed");
        assertThat(skills).allSatisfy(skill -> {
            assertThat(skill.source()).isEqualTo(Skill.BUILT_IN);
            assertThat(skill.name()).isNotBlank().doesNotContain("-");
            assertThat(skill.description()).isNotBlank();
            assertThat(skill.body()).contains("report_findings").doesNotStartWith("---");
        });
    }

    @Test
    void readsThePersonsOwnSkillsAndTheOnesInWorkspaceRepositories() throws IOException {
        Path own = Files.createDirectories(temp.resolve("home/skills"));
        Files.writeString(own.resolve("certs.md"), "---\nname: Check certificates\n---\n1. List them.");
        Files.writeString(own.resolve("README.md"), "How this folder works.");
        Files.writeString(own.resolve("notes.txt"), "not a skill");
        Files.writeString(Files.createDirectories(own.resolve("rollback")).resolve("SKILL.md"), "# Roll back a release\n\n1. Find the last good one.");
        Files.createDirectories(own.resolve("empty-folder"));
        Files.writeString(own.resolve("huge.md"), "x".repeat(250_000));

        Path workspace = Files.createDirectories(temp.resolve("workspace"));
        Files.writeString(Files.createDirectories(workspace.resolve("team-skills/skills")).resolve("deploy-freeze.md"), "1. Check the calendar.");
        Files.writeString(Files.createDirectories(workspace.resolve("checkout/.triage/skills")).resolve("warm-cache.md"), "1. Call the endpoint.");
        Files.writeString(Files.createDirectories(workspace.resolve("pricing/docs")).resolve("not-a-skill.md"), "docs");
        Files.writeString(Files.createDirectories(workspace.resolve(".hidden/skills")).resolve("secret.md"), "no");

        FolderSkillsAdapter adapter = new FolderSkillsAdapter("", temp.resolve("home").toString(), workspace.toString());

        assertThat(adapter.ownFolder()).isEqualTo(own);
        assertThat(adapter.load()).extracting(Skill::id, Skill::name, Skill::source).containsExactly(
                org.assertj.core.groups.Tuple.tuple("checkout/warm-cache", "Warm cache", "checkout"),
                org.assertj.core.groups.Tuple.tuple("team-skills/deploy-freeze", "Deploy freeze", "team-skills"),
                org.assertj.core.groups.Tuple.tuple("certs", "Check certificates", Skill.YOURS),
                org.assertj.core.groups.Tuple.tuple("rollback", "Roll back a release", Skill.YOURS));
    }

    @Test
    void aFolderThatIsNotThereHasNoSkillsAndAnotherFolderCanBeNamed() throws IOException {
        assertThat(new FolderSkillsAdapter("", temp.resolve("nowhere").toString(), temp.resolve("nothing").toString()).load()).isEmpty();

        Path elsewhere = Files.createDirectories(temp.resolve("elsewhere"));
        Files.writeString(elsewhere.resolve("triage-openshift-issue.md"), "---\nname: Our way to triage\n---\n1. Ask the on-call.");
        FolderSkillsAdapter adapter = new FolderSkillsAdapter(elsewhere.toString(), temp.resolve("home").toString(), temp.resolve("nothing").toString());
        assertThat(adapter.ownFolder()).isEqualTo(elsewhere);

        // the person's own file takes the place of the built-in skill with the same name
        List<Skill> all = new SkillUseCase(List.of(new BuiltInSkillsAdapter(), adapter)).list().block();
        assertThat(all).extracting(Skill::id).containsExactly("reproduce-issue", "triage-openshift-issue", "what-changed");
        assertThat(all.get(1).name()).isEqualTo("Our way to triage");
        assertThat(all.get(1).source()).isEqualTo(Skill.YOURS);
    }

    @Test
    void writesAttachedSkillsOutForTheModel() {
        SkillUseCase useCase = new SkillUseCase(List.of(() -> List.of(
                new Skill("a", "Say \"hello\"", "", Skill.YOURS, "1. Say hello."),
                new Skill("b", "Second", "", Skill.YOURS, "1. Say goodbye."))));
        SkillSelectionAdapter adapter = new SkillSelectionAdapter(useCase);

        assertThat(adapter.kind()).isEqualTo("skills");
        assertThat(adapter.describe(List.of("a")).block()).isEqualTo("""
                The user attached a skill to this message. Follow it for the request below.

                <skill name="Say 'hello'">
                1. Say hello.
                </skill>""");
        assertThat(adapter.describe(List.of("b", "a")).block())
                .startsWith("The user attached these skills to this message.")
                .containsSubsequence("<skill name=\"Second\">", "1. Say goodbye.", "</skill>", "<skill name=\"Say 'hello'\">");
    }
}
