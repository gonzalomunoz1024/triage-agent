package com.triage.agent.cluster.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LoginCommandTest {

    @Test
    void anApiUrlBecomesABrowserSignIn() {
        LoginCommand command = LoginCommand.parse("  https://api.east.example.com:6443/  ");

        assertThat(command.server()).isEqualTo("https://api.east.example.com:6443");
        assertThat(command.args()).containsExactly("login", "--web", "--server=https://api.east.example.com:6443");
        assertThat(command.web()).isTrue();
        assertThat(command.shown()).isEqualTo("oc login --web --server=https://api.east.example.com:6443");
    }

    @Test
    void aBareHostGetsHttps() {
        assertThat(LoginCommand.parse("api.east.example.com:6443").server()).isEqualTo("https://api.east.example.com:6443");
    }

    @Test
    void aCopiedLoginCommandKeepsItsTokenOutOfWhatIsShown() {
        LoginCommand command = LoginCommand
                .parse("oc login --token=sha256~AbCdEfGhIjKlMnOpQrStUvWx --server=https://api.east.example.com:6443");

        assertThat(command.args()).containsExactly("login", "--token=sha256~AbCdEfGhIjKlMnOpQrStUvWx",
                "--server=https://api.east.example.com:6443");
        assertThat(command.web()).isFalse();
        assertThat(command.shown()).isEqualTo("oc login --token=[hidden] --server=https://api.east.example.com:6443");
    }

    @Test
    void flagsMayBeWrittenTheOtherWays() {
        LoginCommand spaced = LoginCommand.parse("oc login --token 'sha256~AbCdEfGhIjKlMnOp' -s \"https://api.east.example.com:6443\" --insecure-skip-tls-verify");
        assertThat(spaced.args()).containsExactly("login", "--token=sha256~AbCdEfGhIjKlMnOp",
                "--server=https://api.east.example.com:6443", "--insecure-skip-tls-verify=true");

        LoginCommand positional = LoginCommand.parse("oc login https://api.east.example.com:6443 --web");
        assertThat(positional.args()).containsExactly("login", "--web", "--server=https://api.east.example.com:6443");
        assertThat(positional.web()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "http://api.east.example.com:6443",
            "https://user:pw@api.east.example.com:6443",
            "https://api.east.example.com:6443/some/path",
            "https://api.east.example.com:6443?x=1",
            "api.east.example.com; rm -rf ~",
            "oc delete project checkout",
            "oc login",
            "oc login --server=https://api.east.example.com:6443 --kubeconfig=/tmp/x",
            "oc login --server=https://api.east.example.com:6443 --token=$(cat ~/.ssh/id_rsa)",
            "oc login --server=https://api.east.example.com:6443 --token=short",
            "oc login --server=https://api.east.example.com:6443 extra",
            "oc login --server",
            "oc login --server='https://api.east.example.com:6443",
            "kubectl login https://api.east.example.com:6443",
            "oc login -u dana --server=https://api.east.example.com:6443",
    })
    void refusesWhatIsNotAPlainSignIn(String input) {
        assertThatThrownBy(() -> LoginCommand.parse(input)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void wordsAreSplitLikeAShellWouldWithoutExpandingAnything() {
        assertThat(LoginCommand.words("oc login  --token='a b' \"\" $HOME")).isEqualTo(List.of("oc", "login", "--token=a b", "", "$HOME"));
    }
}
