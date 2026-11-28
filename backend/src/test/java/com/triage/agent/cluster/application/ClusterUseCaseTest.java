package com.triage.agent.cluster.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.cluster.domain.ClusterContext;
import com.triage.agent.cluster.domain.ClusterStatus;
import com.triage.agent.cluster.domain.OcOutcome;
import com.triage.agent.cluster.domain.OcPolicy;
import com.triage.agent.cluster.domain.OcResult;
import com.triage.agent.cluster.ports.outbound.OcCliPort;

import reactor.core.publisher.Mono;

class ClusterUseCaseTest {

    private static final String CONFIG = """
            {"current-context": "checkout/api-east:6443/dana",
             "clusters": [{"name": "api-east:6443", "cluster": {"server": "https://api.east.example:6443"}},
                          {"name": "api-west:6443", "cluster": {"server": "https://api.west.example:6443"}}],
             "contexts": [{"name": "checkout/api-east:6443/dana",
                           "context": {"cluster": "api-east:6443", "namespace": "checkout", "user": "dana"}},
                          {"name": "west", "context": {"cluster": "api-west:6443", "user": "dana"}}],
             "users": [{"name": "dana", "user": {"token": "REDACTED"}}]}
            """;

    private FakeOc oc;
    private ClusterUseCase useCase;

    @BeforeEach
    void setUp() {
        oc = new FakeOc();
        useCase = new ClusterUseCase(oc, new ObjectMapper(), 30, 1000);
    }

    @Test
    void reportsWhenOcIsNotInstalled() {
        oc.binary = null;

        ClusterStatus status = useCase.status(true).block();

        assertThat(status.ocAvailable()).isFalse();
        assertThat(status.problem()).contains("not found");
        assertThat(oc.calls).isEmpty();
    }

    @Test
    void listsContextsWithoutCheckingLoginsUnlessAsked() {
        oc.reply = args -> args.get(0).equals("version")
                ? ok("{\"releaseClientVersion\": \"4.15.12\"}")
                : ok(CONFIG);

        ClusterStatus status = useCase.status(false).block();

        assertThat(status.ocAvailable()).isTrue();
        assertThat(status.ocVersion()).isEqualTo("4.15.12");
        assertThat(status.currentContext()).isEqualTo("checkout/api-east:6443/dana");
        assertThat(status.problem()).isNull();
        assertThat(status.contexts()).containsExactly(
                new ClusterContext("checkout/api-east:6443/dana", "https://api.east.example:6443", "checkout", true,
                        ClusterContext.LOGIN_UNKNOWN, null),
                new ClusterContext("west", "https://api.west.example:6443", null, false, ClusterContext.LOGIN_UNKNOWN,
                        null));
        assertThat(oc.calls).noneMatch(args -> args.get(0).equals("whoami"));
    }

    @Test
    void checksEachLoginWhenAsked() {
        oc.reply = args -> switch (args.get(0)) {
            case "version" -> ok("Client Version: 4.14.1\nKustomize Version: v5.0.1");
            case "config" -> ok(CONFIG);
            default -> args.contains("west")
                    ? new OcResult(1, "", "error: You must be logged in to the server (Unauthorized)", false, false)
                    : ok("dana\n");
        };

        ClusterStatus status = useCase.status(true).block();

        assertThat(status.ocVersion()).isEqualTo("4.14.1");
        assertThat(status.contexts()).extracting(ClusterContext::login)
                .containsExactly(ClusterContext.LOGIN_OK, ClusterContext.LOGIN_EXPIRED);
        assertThat(status.contexts().get(0).user()).isEqualTo("dana");
    }

    @Test
    void anUnreachableClusterIsNotCalledExpired() {
        oc.reply = args -> switch (args.get(0)) {
            case "version" -> ok("{}");
            case "config" -> ok(CONFIG);
            default -> new OcResult(1, "", "Unable to connect to the server: dial tcp: i/o timeout", false, false);
        };

        assertThat(useCase.status(true).block().contexts()).extracting(ClusterContext::login)
                .containsOnly(ClusterContext.LOGIN_UNREACHABLE);
    }

    @Test
    void saysHowToLogInWhenThereAreNoContexts() {
        oc.reply = args -> ok("{}");

        ClusterStatus status = useCase.status(false).block();

        assertThat(status.contexts()).isEmpty();
        assertThat(status.problem()).contains("oc login");
    }

    @Test
    void runsAnAllowedCommandAndShowsExactlyWhatRan() {
        oc.reply = args -> ok("NAME         READY   STATUS\ncheckout-1   0/1     CrashLoopBackOff\n");

        OcOutcome outcome = useCase.runReadOnly(List.of("oc", "get", "pods", "-n", "checkout")).block();

        assertThat(outcome.kind()).isEqualTo(OcOutcome.Kind.OK);
        assertThat(outcome.commandLine()).isEqualTo("oc get pods -n checkout " + OcPolicy.REQUEST_TIMEOUT);
        assertThat(outcome.text()).startsWith("$ oc get pods -n checkout").contains("CrashLoopBackOff");
        assertThat(oc.calls).containsExactly(List.of("get", "pods", "-n", "checkout", OcPolicy.REQUEST_TIMEOUT));
    }

    @Test
    void blocksAForbiddenCommandWithoutRunningAnything() {
        OcOutcome outcome = useCase.runReadOnly(List.of("delete", "pod", "checkout-1")).block();

        assertThat(outcome.kind()).isEqualTo(OcOutcome.Kind.BLOCKED);
        assertThat(outcome.commandLine()).isEqualTo("oc delete pod checkout-1");
        assertThat(outcome.text()).startsWith("BLOCKED:").contains("read-only").endsWith("Nothing was run.");
        assertThat(oc.calls).isEmpty();
    }

    @Test
    void redactsCredentialsInOutput() {
        oc.reply = args -> ok("env DB_PASSWORD=hunter2hunter\nAuthorization: Bearer abcdefghijklmnopqrstuvwxyz");

        OcOutcome outcome = useCase.runReadOnly(List.of("logs", "checkout-1")).block();

        assertThat(outcome.text()).contains("DB_PASSWORD=[redacted]").contains("Bearer [redacted]")
                .doesNotContain("hunter2");
    }

    @Test
    void tellsTheAgentToStopWhenTheLoginHasExpired() {
        oc.reply = args -> new OcResult(1, "", "error: You must be logged in to the server (Unauthorized)", false, false);

        OcOutcome outcome = useCase.runReadOnly(List.of("get", "pods")).block();

        assertThat(outcome.kind()).isEqualTo(OcOutcome.Kind.FAILED);
        assertThat(outcome.text()).contains("[exit code 1]").contains("Do not retry").contains("oc login");
    }

    @Test
    void reportsFailuresTimeoutsAndEmptyOutput() {
        oc.reply = args -> new OcResult(1, "", "Error from server (NotFound): pods \"x\" not found", false, false);
        OcOutcome notFound = useCase.runReadOnly(List.of("get", "pod", "x")).block();
        assertThat(notFound.kind()).isEqualTo(OcOutcome.Kind.FAILED);
        assertThat(notFound.text()).contains("NotFound").contains("[exit code 1]").doesNotContain("Do not retry");

        oc.reply = args -> new OcResult(-1, "partial", "", true, false);
        OcOutcome timedOut = useCase.runReadOnly(List.of("get", "pods", "-A")).block();
        assertThat(timedOut.kind()).isEqualTo(OcOutcome.Kind.FAILED);
        assertThat(timedOut.text()).contains("partial").contains("no result after 30 seconds");

        oc.reply = args -> ok("");
        assertThat(useCase.runReadOnly(List.of("get", "pods")).block().text()).contains("(no output)");

        oc.reply = args -> new OcResult(0, "", "No resources found in checkout namespace.", false, false);
        OcOutcome empty = useCase.runReadOnly(List.of("get", "pods")).block();
        assertThat(empty.kind()).isEqualTo(OcOutcome.Kind.OK);
        assertThat(empty.text()).contains("No resources found");
    }

    @Test
    void cutsLongOutputKeepingTheEndOfLogsAndTheStartOfEverythingElse() {
        String body = "first line\n" + "x".repeat(5000) + "\nlast line";
        oc.reply = args -> ok(body);

        String logs = useCase.runReadOnly(List.of("logs", "checkout-1")).block().text();
        assertThat(logs).contains("last line").doesNotContain("first line").contains("showing the last 1000 of");

        String table = useCase.runReadOnly(List.of("get", "pods", "-A")).block().text();
        assertThat(table).contains("first line").doesNotContain("last line").contains("showing the first 1000 of");
    }

    @Test
    void failsCleanlyWhenOcIsMissingOrCannotStart() {
        oc.reply = args -> {
            throw new IllegalStateException("exec format error");
        };
        OcOutcome broken = useCase.runReadOnly(List.of("get", "pods")).block();
        assertThat(broken.kind()).isEqualTo(OcOutcome.Kind.FAILED);
        assertThat(broken.text()).contains("Could not start oc").contains("exec format error");

        oc.binary = null;
        OcOutcome missing = useCase.runReadOnly(List.of("get", "pods")).block();
        assertThat(missing.kind()).isEqualTo(OcOutcome.Kind.FAILED);
        assertThat(missing.text()).contains("not installed");
    }

    @Test
    void quotesArgumentsForDisplayOnly() {
        assertThat(ClusterUseCase.commandLine(List.of("get", "pods", "-l", "app in (a,b)", "-o", "jsonpath={.items[*].metadata.name}")))
                .isEqualTo("oc get pods -l 'app in (a,b)' -o 'jsonpath={.items[*].metadata.name}'");
        assertThat(ClusterUseCase.commandLine(List.of("kubectl", "get", "it's"))).isEqualTo("oc get 'it'\\''s'");
    }

    private static OcResult ok(String stdout) {
        return new OcResult(0, stdout, "", false, false);
    }

    private static final class FakeOc implements OcCliPort {
        String binary = "/usr/local/bin/oc";
        Function<List<String>, OcResult> reply = args -> ok("");
        final List<List<String>> calls = new ArrayList<>();

        @Override
        public Optional<String> binary() {
            return Optional.ofNullable(binary);
        }

        @Override
        public Mono<OcResult> run(List<String> args, Duration timeout) {
            return Mono.fromCallable(() -> {
                calls.add(List.copyOf(args));
                return reply.apply(args);
            });
        }
    }
}
