package com.triage.agent.cluster.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OcPolicyTest {

    private static List<String> split(String command) {
        return Arrays.asList(command.split(" "));
    }

    private static List<String> allowed(String command) {
        OcPolicy.Decision decision = OcPolicy.check(split(command));
        assertThat(decision).as(command).isInstanceOf(OcPolicy.Allowed.class);
        return ((OcPolicy.Allowed) decision).args();
    }

    private static String denied(List<String> args) {
        OcPolicy.Decision decision = OcPolicy.check(args);
        assertThat(decision).as(String.valueOf(args)).isInstanceOf(OcPolicy.Denied.class);
        return ((OcPolicy.Denied) decision).reason();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "get pods -n checkout",
            "get pods -A -o wide",
            "get pod/checkout-1 -n checkout -o yaml",
            "get deploy,svc,route -n checkout --show-labels",
            "get events -n checkout --sort-by .lastTimestamp",
            "get pods -n checkout -l app=checkout --field-selector status.phase!=Running",
            "get pods -n checkout -o jsonpath={.items[*].status.phase}",
            "--context prod-east -n checkout get pods",
            "describe pod checkout-1 -n checkout",
            "describe secret db-credentials -n checkout",
            "get secrets -n checkout",
            "get secrets -n checkout -o name",
            "logs checkout-1 -n checkout -c app --previous --timestamps",
            "logs deploy/checkout -n checkout --since 15m --all-containers",
            "events -n checkout --for pod/checkout-1 --types Warning",
            "status -n checkout --suggest",
            "top pods -n checkout --containers",
            "adm top nodes",
            "rollout status deploy/checkout -n checkout",
            "rollout history deploy/checkout -n checkout --revision 3",
            "auth can-i get pods -n checkout",
            "api-resources --namespaced=true -o name",
            "explain deployment.spec.strategy --recursive",
            "version --client",
            "whoami --show-server",
            "projects",
            "project",
            "config get-contexts",
            "config current-context",
            "cluster-info",
            "get pods --help",
    })
    void allowsReadOnlyCommands(String command) {
        allowed(command);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "delete pod checkout-1 -n checkout",
            "apply -f deploy.yaml",
            "edit deploy/checkout",
            "patch deploy/checkout -p {}",
            "scale deploy/checkout --replicas 0",
            "exec checkout-1 -- cat /etc/passwd",
            "rsh checkout-1",
            "debug node/worker-1",
            "cp checkout-1:/tmp/x .",
            "port-forward svc/checkout 8080",
            "login --token abc --server https://api.example:6443",
            "logout",
            "extract secret/db-credentials",
            "create token builder",
            "sa get-token builder",
            "new-project scratch",
            "set env deploy/checkout A=b",
            "adm policy add-role-to-user admin someone",
            "adm must-gather",
            "adm drain worker-1",
            "rollout restart deploy/checkout",
            "rollout undo deploy/checkout",
            "config view --raw",
            "config view",
            "config use-context other",
            "config set-context --current --namespace x",
            "project other",
            "cluster-info dump",
            "auth reconcile -f rbac.yaml",
            "plugin list",
            "proxy",
            "run shell --image busybox",
    })
    void refusesAnythingThatChangesStateOrOpensAShell(String command) {
        assertThat(denied(split(command))).isNotBlank();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "whoami -t",
            "whoami --show-token",
            "get pods --token abc",
            "get pods --kubeconfig /tmp/other",
            "get pods --as system:admin",
            "get pods --server https://elsewhere:6443",
            "get pods -s https://elsewhere:6443",
            "get pods --insecure-skip-tls-verify",
            "get pods -v=9",
            "get pods --v 9",
            "get --raw /api/v1/namespaces/x/secrets",
            "get pods -f pods.yaml",
            "get -k ./overlay",
            "get pods -o go-template-file=/etc/passwd",
            "get pods -o jsonpath-file=/etc/passwd",
            "get pods -o custom-columns-file=/etc/passwd",
            "get pods --template {{.}}",
            "get pods --user other",
            "get pods --cluster other",
            "get pods --cache-dir /tmp/x",
    })
    void refusesFlagsThatExposeCredentialsOrReadFiles(String command) {
        assertThat(denied(split(command))).isNotBlank();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "get secret db-credentials -n checkout -o yaml",
            "get secrets -n checkout -o json",
            "get secret/db-credentials -o jsonpath={.data.password}",
            "get pods,secrets -o yaml",
            "get Secret db -o yaml",
            "get secrets.v1. -o yaml",
            "get secret -o custom-columns=A:.data",
            "get secret db -o go-template={{.data}}",
            "get secret db -ojson",
            "get oauthaccesstokens -o yaml",
            "get pod/x secret/db -o yaml",
            "-o yaml get secret db",
    })
    void neverReadsSecretValues(String command) {
        assertThat(denied(split(command))).contains("secrets");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "get pods -w",
            "get pods --watch",
            "get pods --watch-only",
            "logs checkout-1 -f",
            "logs checkout-1 --follow",
    })
    void refusesStreaming(String command) {
        assertThat(denied(split(command))).contains("stream");
    }

    @Test
    void stripsTheProgramNameAndAddsARequestTimeout() {
        assertThat(allowed("oc get pods -n checkout"))
                .containsExactly("get", "pods", "-n", "checkout", OcPolicy.REQUEST_TIMEOUT);
        assertThat(allowed("kubectl get pods")).startsWith("get", "pods");
        assertThat(allowed("get pods --request-timeout 5s")).doesNotContain(OcPolicy.REQUEST_TIMEOUT);
    }

    @Test
    void understandsAttachedShortFlags() {
        assertThat(allowed("get pods -owide -ncheckout")).contains("-o", "wide", "-n", "checkout");
        assertThat(allowed("get pods -o=json")).contains("-o", "json");
        assertThat(denied(split("get pods -Aowide"))).contains("separately");
    }

    @Test
    void boundsHowMuchLogIsRead() {
        assertThat(allowed("logs checkout-1")).contains("--tail=" + OcPolicy.DEFAULT_TAIL);
        assertThat(allowed("logs checkout-1 --tail 50")).contains("--tail=50").doesNotContain("--tail");
        assertThat(allowed("logs checkout-1 --tail=-1")).contains("--tail=" + OcPolicy.MAX_TAIL);
        assertThat(allowed("logs checkout-1 --tail 999999")).contains("--tail=" + OcPolicy.MAX_TAIL);
        assertThat(allowed("logs checkout-1 --since 1h")).contains("--tail=" + OcPolicy.DEFAULT_TAIL);
    }

    @Test
    void rolloutStatusNeverWaits() {
        assertThat(allowed("rollout status deploy/checkout")).contains("--watch=false");
        assertThat(allowed("rollout status deploy/checkout --watch=false")).containsOnlyOnce("--watch=false");
        assertThat(allowed("rollout history deploy/checkout")).doesNotContain("--watch=false");
    }

    @Test
    void refusesMalformedInput() {
        assertThat(denied(null)).contains("No command");
        assertThat(denied(List.of())).contains("No command");
        assertThat(denied(List.of("oc"))).contains("No command");
        assertThat(denied(List.of("-n", "checkout"))).contains("No oc command");
        assertThat(denied(List.of("get", "pods", "-n"))).contains("needs a value");
        assertThat(denied(List.of("get", "pods\n--token=abc"))).contains("control characters");
        assertThat(denied(List.of("get", ""))).contains("Empty");
        assertThat(denied(List.of("get", "x".repeat(OcPolicy.MAX_ARG_CHARS + 1)))).contains("longer");
        assertThat(denied(Collections.nCopies(OcPolicy.MAX_ARGS + 1, "get"))).contains("Too many");
        assertThat(denied(List.of("get", "pods", "-"))).contains("standard input");
    }

    @Test
    void refusesShellSyntaxEvenThoughNoShellRuns() {
        assertThat(denied(split("get pods;rm -n x"))).contains("shell syntax");
        assertThat(denied(split("get pods && oc delete pod x"))).contains("shell syntax");
        assertThat(denied(split("get pods | grep checkout"))).contains("shell syntax");
        assertThat(denied(split("get pods > /tmp/out"))).contains("shell syntax");
        assertThat(denied(split("get $(whoami)"))).contains("shell syntax");
        // selectors and jsonpath are flag values, where these characters are ordinary
        allowed("get pods -l app!=checkout -o jsonpath={.items[?(@.status.phase==\"Failed\")].metadata.name}");
        allowed("auth can-i * * -n checkout");
        allowed("auth can-i get pods --subresource log");
    }

    @Test
    void knowsTheWordsAnAllowedCommandStartsWith() {
        for (String word : List.of("get", "describe", "logs", "events", "top", "rollout", "auth", "adm", "config",
                "whoami", "version")) {
            assertThat(OcPolicy.startsCommand(word)).as(word).isTrue();
        }
        // not an oc command at all, or one that is never allowed: such a word names another program
        for (String word : List.of("grep", "curl", "git", "delete", "exec", "apply", "oc", "", "GET")) {
            assertThat(OcPolicy.startsCommand(word)).as(word).isFalse();
        }
        assertThat(OcPolicy.startsCommand(null)).isFalse();
    }

    @Test
    void explainsWhatIsAllowedWhenAVerbIsRefused() {
        assertThat(denied(split("delete pod x"))).contains("oc delete").contains("read-only").contains("logs");
        assertThat(denied(split("adm drain x"))).contains("oc adm drain").contains("top");
    }
}
