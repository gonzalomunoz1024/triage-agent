package com.triage.agent.project.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class ProjectDraftTest {

    @Test
    void whatIsKeptIsTrimmedAndEachThingOnce() {
        ProjectDraft draft = new ProjectDraft("  Checkout  ", List.of(
                new ProjectRepo(" checkout ", " https://github.com/acme/checkout.git ", " main "),
                new ProjectRepo("pricing", "", " "),
                new ProjectRepo("checkout", null, "other")),
                List.of(new ProjectCluster("https://api.prod:6443", "prod-admin", "Prod"),
                        new ProjectCluster("https://api.prod:6443", "prod-viewer", "Prod again"),
                        new ProjectCluster(null, "kind-local", " "),
                        new ProjectCluster("", "kind-local", "twice")),
                List.of(" what-changed ", "what-changed", "", "reproduce-issue"), " copilot ");

        ProjectDraft checked = draft.checked();

        assertThat(checked.name()).isEqualTo("Checkout");
        assertThat(checked.repos()).containsExactly(new ProjectRepo("checkout", "https://github.com/acme/checkout.git", "main"),
                new ProjectRepo("pricing", null, null));
        assertThat(checked.clusters()).containsExactly(new ProjectCluster("https://api.prod:6443", "prod-admin", "Prod"),
                new ProjectCluster(null, "kind-local", "kind-local"));
        assertThat(checked.skills()).containsExactly("what-changed", "reproduce-issue");
        assertThat(checked.agent()).isEqualTo("copilot");
        assertThat(new ProjectDraft("x", List.of(new ProjectRepo("a", null, null)), null, null, " ").checked().agent()).isNull();
    }

    @Test
    void listsLeftOutAreEmptyAndNeverNull() {
        ProjectDraft draft = new ProjectDraft("x", null, null, null, null);

        assertThat(draft.repos()).isEmpty();
        assertThat(draft.clusters()).isEmpty();
        assertThat(draft.skills()).isEmpty();
    }

    @Test
    void credentialsNeverStayInAnOrigin() {
        assertThat(ProjectDraft.withoutCredentials("https://me:s3cret@github.com/acme/checkout.git"))
                .isEqualTo("https://github.com/acme/checkout.git");
        assertThat(ProjectDraft.withoutCredentials("https://ghp_token123@github.com/acme/checkout"))
                .isEqualTo("https://github.com/acme/checkout");
        assertThat(ProjectDraft.withoutCredentials("http://oauth2:abc@gitlab.example.com:8080/a/b.git"))
                .isEqualTo("http://gitlab.example.com:8080/a/b.git");
        assertThat(ProjectDraft.withoutCredentials("ssh://git:pw@github.com/acme/x.git")).isEqualTo("ssh://git@github.com/acme/x.git");
        assertThat(ProjectDraft.withoutCredentials("user:pw@github.example.com:acme/x.git")).isEqualTo("user@github.example.com:acme/x.git");
        // nothing secret in these
        assertThat(ProjectDraft.withoutCredentials("git@github.com:acme/checkout.git")).isEqualTo("git@github.com:acme/checkout.git");
        assertThat(ProjectDraft.withoutCredentials("ssh://git@github.com/acme/x.git")).isEqualTo("ssh://git@github.com/acme/x.git");
        assertThat(ProjectDraft.withoutCredentials("https://github.com/acme/a@b")).isEqualTo("https://github.com/acme/a@b");
        assertThat(ProjectDraft.withoutCredentials("acme/checkout")).isEqualTo("acme/checkout");

        ProjectDraft checked = new ProjectDraft("x", List.of(new ProjectRepo("checkout", "https://me:s3cret@github.com/acme/checkout", null)),
                List.of(new ProjectCluster("https://admin:pw@api.prod:6443", "prod", "Prod")), null, null).checked();
        assertThat(checked.repos().get(0).origin()).isEqualTo("https://github.com/acme/checkout");
        assertThat(checked.clusters().get(0).server()).isEqualTo("https://api.prod:6443");
    }

    @Test
    void aDraftThatCannotBeKeptSaysWhatToChange() {
        List<ProjectRepo> one = List.of(new ProjectRepo("checkout", null, null));

        refused(new ProjectDraft("  ", one, null, null, null), "Give the project a name.");
        refused(new ProjectDraft(null, one, null, null, null), "Give the project a name.");
        refused(new ProjectDraft("x".repeat(81), one, null, null, null), "at most 80 characters");
        assertThat(new ProjectDraft("x".repeat(80), one, null, null, null).checked().name()).hasSize(80);
        refused(new ProjectDraft("two\nlines", one, null, null, null), "one line");
        refused(new ProjectDraft("Empty", List.of(), List.of(), List.of("what-changed"), null), "at least one repository or cluster");
        refused(new ProjectDraft("x", List.of(new ProjectRepo("acme/checkout", null, null)), null, null, null),
                "acme/checkout is not the name of a folder");
        refused(new ProjectDraft("x", List.of(new ProjectRepo("..", null, null)), null, null, null), "not the name of a folder");
        refused(new ProjectDraft("x", List.of(new ProjectRepo(".", null, null)), null, null, null), "not the name of a folder");
        refused(new ProjectDraft("x", List.of(new ProjectRepo("a\\b", null, null)), null, null, null), "not the name of a folder");
        refused(new ProjectDraft("x", List.of(new ProjectRepo(" ", null, null)), null, null, null), "has no name");
        refused(new ProjectDraft("x", List.of(new ProjectRepo("checkout", null, "b".repeat(201))), null, null, null),
                "The branch of checkout is longer than 200 characters");
        refused(new ProjectDraft("x", null, List.of(new ProjectCluster("https://api", " ", "Prod")), null, null), "has no login");
        refused(new ProjectDraft("x", repos(51), null, null, null), "at most 50 repositories");
        assertThat(new ProjectDraft("x", repos(50), null, null, null).checked().repos()).hasSize(50);
        refused(new ProjectDraft("x", null, IntStream.range(0, 21).mapToObj(i -> new ProjectCluster(null, "c" + i, "c" + i)).toList(),
                null, null), "at most 20 clusters");
        refused(new ProjectDraft("x", one, null, List.of("a", "b", "c", "d", "e", "f"), null), "at most 5 skills");
        refused(new ProjectDraft("x", one, null, null, "not an agent"), "There is no agent called not an agent");
    }

    private static List<ProjectRepo> repos(int count) {
        return IntStream.range(0, count).mapToObj(i -> new ProjectRepo("repo-" + i, null, null)).toList();
    }

    private static void refused(ProjectDraft draft, String words) {
        assertThatThrownBy(draft::checked).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(words);
    }
}
