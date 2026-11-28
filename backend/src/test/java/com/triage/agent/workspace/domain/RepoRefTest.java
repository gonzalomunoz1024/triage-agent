package com.triage.agent.workspace.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class RepoRefTest {

    @ParameterizedTest
    @CsvSource({
            "https://github.com/acme/checkout.git,           github.com,              acme/checkout,     checkout",
            "https://github.com/acme/checkout,               github.com,              acme/checkout,     checkout",
            "https://GitHub.com/acme/checkout/,              github.com,              acme/checkout,     checkout",
            "https://git.example.com:8443/team/sub/App-1-ui, git.example.com:8443,    team/sub/App-1-ui, App-1-ui",
            "ssh://git@git.example.com:7999/proj/repo.git,   git.example.com:7999,    proj/repo,         repo",
            "git@github.com:acme/checkout.git,               github.com,              acme/checkout,     checkout",
            "git.example.com:acme/checkout,                  git.example.com,         acme/checkout,     checkout",
            "https://git.example.com/scm/~jdoe/notes.git,    git.example.com,         scm/~jdoe/notes,   notes",
    })
    void readsCloneUrls(String text, String host, String path, String name) {
        RepoRef ref = RepoRef.parse(text, null);

        assertThat(ref.host()).isEqualTo(host);
        assertThat(ref.path()).isEqualTo(path);
        assertThat(ref.name()).isEqualTo(name);
        assertThat(ref.bare()).isFalse();
        // the URL goes to git as it was typed, apart from a trailing slash
        assertThat(ref.cloneUrl()).isEqualTo(text.replaceAll("/$", ""));
    }

    @ParameterizedTest
    @CsvSource({
            "'',                                   https://github.com/acme/checkout.git,              github.com",
            "https://github.com,                   https://github.com/acme/checkout.git,              github.com",
            "https://git.example.com/,             https://git.example.com/acme/checkout.git,         git.example.com",
            "git.example.com,                      https://git.example.com/acme/checkout.git,         git.example.com",
            "git@git.example.com,                  git@git.example.com:acme/checkout.git,             git.example.com",
            "git@git.example.com:,                 git@git.example.com:acme/checkout.git,             git.example.com",
            "ssh://git@git.example.com:7999,       ssh://git@git.example.com:7999/acme/checkout.git,  git.example.com:7999",
            "https://git.example.com/scm,          https://git.example.com/scm/acme/checkout.git,     git.example.com",
            "not a base,                           https://github.com/acme/checkout.git,              github.com",
            "--upload-pack=evil,                   https://github.com/acme/checkout.git,              github.com",
    })
    void turnsOwnerSlashNameIntoACloneUrlOnTheBase(String base, String url, String host) {
        RepoRef ref = RepoRef.parse("acme/checkout", base);

        assertThat(ref.cloneUrl()).isEqualTo(url);
        assertThat(ref.host()).isEqualTo(host);
        assertThat(ref.path()).isEqualTo("acme/checkout");
        assertThat(ref.name()).isEqualTo("checkout");
    }

    @Test
    void aBareNameCanOnlyMeanARepositoryAlreadyThere() {
        RepoRef ref = RepoRef.parse("  App-1-studio-cd ", "https://github.com");

        assertThat(ref.bare()).isTrue();
        assertThat(ref.name()).isEqualTo("App-1-studio-cd");
        assertThat(ref.host()).isNull();
        assertThat(ref.cloneUrl()).isNull();
        assertThat(ref.identity()).isNull();
    }

    @Test
    void readsAFolderOnThisMachine() {
        RepoRef ref = RepoRef.parse("file:///tmp/remotes/checkout.git", null);

        assertThat(ref.host()).isEqualTo(RepoRef.LOCAL);
        assertThat(ref.name()).isEqualTo("checkout");
        assertThat(ref.cloneUrl()).isEqualTo("file:///tmp/remotes/checkout.git");
        assertThat(ref.identity()).isEqualTo("local//tmp/remotes/checkout");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "--upload-pack=touch /tmp/pwned",
            "-u",
            "https://github.com/acme/check out",
            "https://user:secret@github.com/acme/checkout.git",
            "https://token@github.com/acme/checkout.git",
            "ssh://git:secret@github.com/acme/checkout.git",
            "http://github.com/acme/checkout.git",
            "ext::sh -c touch% /tmp/pwned",
            "ext::ssh",
            "ftp://example.com/acme/checkout",
            "https://github.com/acme/../../etc",
            "../outside",
            "acme/..",
            "/etc/passwd",
            "~/somewhere",
            "https://github.com",
            "https://github.com/",
            "acme/.hidden",
            "https://github.com/acme/-rf",
            "a$(whoami)",
            "a;b",
            "a|b",
    })
    void refusesWhatIsNotARepository(String text) {
        assertThatThrownBy(() -> RepoRef.parse(text, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sshUrlsMayNameTheirUser() {
        assertThat(RepoRef.parse("ssh://git@github.com/acme/checkout.git", null).host()).isEqualTo("github.com");
    }

    @Test
    void neverEchoesCredentials() {
        assertThatThrownBy(() -> RepoRef.parse("https://user:hunter2@github.com/acme/checkout.git", null))
                .hasMessageNotContaining("hunter2");
        assertThat(RepoRef.withoutCredentials("https://user:hunter2@github.com/acme/checkout.git"))
                .isEqualTo("https://github.com/acme/checkout.git");
        assertThat(RepoRef.withoutCredentials("git@github.com:acme/checkout.git")).isEqualTo("git@github.com:acme/checkout.git");
        assertThat(RepoRef.withoutCredentials(null)).isNull();
    }

    @ParameterizedTest
    @CsvSource({
            "https://github.com/acme/checkout.git,              github.com,           checkout",
            "https://user:token@github.com/acme/checkout.git,   github.com,           checkout",
            "git@github.com:acme/checkout.git,                  github.com,           checkout",
            "ssh://git@git.example.com:7999/proj/repo.git,      git.example.com:7999, repo",
            "http://git.example.com/acme/checkout,              git.example.com,      checkout",
            "/tmp/remotes/checkout,                             local,                checkout",
            "file:///tmp/remotes/checkout.git,                  local,                checkout",
    })
    void readsTheOriginOfAnExistingClone(String origin, String host, String name) {
        RepoRef ref = RepoRef.ofOrigin(origin);

        assertThat(ref.host()).isEqualTo(host);
        assertThat(ref.name()).isEqualTo(name);
    }

    @Test
    void anOriginItCannotReadIsNull() {
        assertThat(RepoRef.ofOrigin(null)).isNull();
        assertThat(RepoRef.ofOrigin("  ")).isNull();
        assertThat(RepoRef.ofOrigin("something odd")).isNull();
    }

    @Test
    void theSameRepositoryHasOneIdentityWhateverItsSpelling() {
        assertThat(RepoRef.parse("https://GitHub.com/Acme/Checkout.git", null).identity())
                .isEqualTo(RepoRef.parse("git@github.com:acme/checkout", null).identity())
                .isEqualTo(RepoRef.parse("acme/checkout", "https://github.com").identity())
                .isEqualTo("github.com/acme/checkout");
    }

    @Test
    void knowsAUsableBase() {
        assertThat(RepoRef.validBase("https://github.com")).isTrue();
        assertThat(RepoRef.validBase("git@git.example.com")).isTrue();
        assertThat(RepoRef.validBase("ssh://git@git.example.com:7999")).isTrue();
        assertThat(RepoRef.validBase("")).isFalse();
        assertThat(RepoRef.validBase(null)).isFalse();
        assertThat(RepoRef.validBase("http://git.example.com")).isFalse();
        assertThat(RepoRef.validBase("-oProxyCommand=evil")).isFalse();
        assertThat(RepoRef.validBase("two words")).isFalse();
    }
}
