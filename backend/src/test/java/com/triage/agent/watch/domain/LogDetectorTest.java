package com.triage.agent.watch.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LogDetectorTest {

    private static final Instant AT = Instant.parse("2026-11-28T10:00:00Z");

    private static List<LogLine> lines(String... texts) {
        List<LogLine> lines = new ArrayList<>();
        for (String text : texts) {
            lines.add(new LogLine(0, AT, "checkout-7d9f8b6c5-x2x7q", "checkout", text, false));
        }
        return lines;
    }

    private static List<LogDetector.Found> detect(String... texts) {
        return LogDetector.detect(lines(texts), List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ERROR Readiness check failed, shutting down",
            "2026-11-28 10:00:02.113 ERROR 1 --- [main] c.e.Checkout : could not reach pricing",
            "[ERROR] connection lost",
            "error: listen tcp :8080: bind: address already in use",
            "FATAL could not open the database",
            "{\"level\":\"error\",\"msg\":\"payment failed\",\"order\":4711}",
            "{\"ts\":1,\"severity\":\"CRITICAL\",\"message\":\"disk full\"}",
            "level=error msg=\"cannot dial upstream\"",
            "time=\"2026-11-28T10:00:00Z\" level=fatal msg=\"no config\"",
            "E1128 10:00:02.000000       1 reflector.go:138] Failed to watch",
            "java.net.ConnectException: Connection refused: pricing-service:8080",
            "Exception in thread \"main\" java.lang.IllegalStateException: no pricing url",
            "Traceback (most recent call last):",
            "panic: runtime error: invalid memory address or nil pointer dereference",
            "fatal error: concurrent map writes",
            "TypeError: Cannot read properties of undefined (reading 'length')",
            "UnhandledPromiseRejectionWarning: something broke",
            "SEVERE: Servlet.service() threw exception",
    })
    void readsAsAnError(String line) {
        assertThat(LogDetector.isError(line)).as(line).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "INFO  Starting checkout 1.4.2",
            "INFO retrying after error, attempt 2",
            "2026-11-28 10:00:02.113  WARN 1 --- [main] c.e.Checkout : slow answer from pricing",
            "{\"level\":\"info\",\"msg\":\"recovered from error\"}",
            "level=info msg=\"error budget is fine\"",
            "I1128 10:00:02.000000       1 leaderelection.go:248] attempting to acquire leader lease",
            "W1128 10:00:02.000000       1 warnings.go:70] deprecated",
            "DEBUG error_count=0",
            "GET /errors/123 200 12ms",
            "handled 3 requests with 0 errors",
            "the terror of it",
            "",
    })
    void doesNotReadAsAnError(String line) {
        assertThat(LogDetector.isError(line)).as(line).isFalse();
    }

    @Test
    void aJavaExceptionTakesItsStackTraceWithIt() {
        List<LogDetector.Found> found = detect(
                "INFO  Starting checkout 1.4.2",
                "ERROR could not price the cart",
                "java.net.ConnectException: Connection refused: pricing-service:8080",
                "\tat com.example.Pricing.call(Pricing.java:42)",
                "\tat com.example.Checkout.price(Checkout.java:17)",
                "Caused by: java.io.IOException: closed",
                "\t... 12 more",
                "INFO  shutting down");

        assertThat(found).singleElement().satisfies(one -> {
            assertThat(one.kind()).isEqualTo(Signal.ERROR);
            assertThat(one.title()).isEqualTo("ERROR could not price the cart");
            assertThat(one.stack()).isTrue();
            assertThat(one.first()).isEqualTo(1);
            assertThat(one.last()).isEqualTo(6);
            assertThat(one.lines()).hasSize(6).contains("\tat com.example.Pricing.call(Pricing.java:42)");
        });
    }

    @Test
    void aPythonTracebackIsNamedAfterItsLastLine() {
        List<LogDetector.Found> found = detect(
                "Traceback (most recent call last):",
                "  File \"/app/main.py\", line 12, in <module>",
                "    run()",
                "KeyError: 'PRICING_URL'",
                "INFO next");

        assertThat(found).singleElement().satisfies(one -> {
            assertThat(one.title()).isEqualTo("KeyError: 'PRICING_URL'");
            assertThat(one.stack()).isTrue();
            assertThat(one.lines()).hasSize(4);
        });
    }

    @Test
    void aGoPanicTakesItsGoroutines() {
        List<LogDetector.Found> found = detect(
                "panic: runtime error: index out of range [3] with length 3",
                "",
                "goroutine 1 [running]:",
                "main.main()",
                "\t/app/main.go:14 +0x1d");

        assertThat(found).isNotEmpty();
        assertThat(found.get(0).title()).startsWith("panic: runtime error");
    }

    @Test
    void twoErrorsInARowAreTwoFindings() {
        List<LogDetector.Found> found = detect("ERROR first thing failed", "ERROR second thing failed");

        assertThat(found).extracting(LogDetector.Found::title)
                .containsExactly("ERROR first thing failed", "ERROR second thing failed");
    }

    @Test
    void theSameFaultWithOtherNumbersHasTheSameKey() {
        List<LogDetector.Found> found = detect(
                "ERROR order 4711 failed for user 9f1c2e7a-1b2c-4d5e-8f90-123456789abc after 31ms",
                "ERROR order 4712 failed for user 0a1b2c3d-1b2c-4d5e-8f90-abcdef012345 after 9ms");

        assertThat(found).hasSize(2);
        assertThat(found.get(0).key()).isEqualTo(found.get(1).key());
        assertThat(found.get(0).key()).contains("order # failed").doesNotContain("4711");
    }

    @Test
    void aStructuredLineIsShownByItsMessage() {
        List<LogDetector.Found> found = detect(
                "{\"ts\":\"2026-11-28T10:00:00Z\",\"level\":\"error\",\"msg\":\"payment 17 failed\",\"trace\":\"abc123def\"}");

        assertThat(found).singleElement().satisfies(one -> {
            assertThat(one.title()).isEqualTo("payment 17 failed");
            assertThat(one.key()).isEqualTo("payment # failed");
        });
    }

    @Test
    void aPatternOfThePersonsOwnIsFoundOnLinesThatAreNotErrors() {
        List<LogDetector.Found> found = LogDetector.detect(
                lines("INFO circuit breaker OPEN for pricing", "INFO all good", "ERROR circuit breaker OPEN for pricing"),
                List.of(Pattern.compile("circuit breaker OPEN")));

        assertThat(found).extracting(LogDetector.Found::kind).containsExactly(Signal.PATTERN, Signal.ERROR);
        assertThat(found.get(0).key()).startsWith("circuit breaker OPEN|");
    }

    @Test
    void aLongLineIsCutForTheTitleAndALongTraceIsCut() {
        String[] trace = new String[40];
        trace[0] = "ERROR " + "x".repeat(400);
        for (int i = 1; i < trace.length; i++) {
            trace[i] = "\tat com.example.Deep.call(Deep.java:" + i + ")";
        }

        List<LogDetector.Found> found = detect(trace);

        assertThat(found).singleElement().satisfies(one -> {
            assertThat(one.title().length()).isLessThanOrEqualTo(LogDetector.MAX_TITLE_CHARS);
            assertThat(one.lines()).hasSize(LogDetector.MAX_LINES);
            assertThat(one.last()).isEqualTo(39);
        });
    }

    @Test
    void nothingIsFoundInAQuietLog() {
        assertThat(detect("INFO started", "INFO ready", "DEBUG tick")).isEmpty();
        assertThat(LogDetector.detect(List.of(), List.of())).isEmpty();
    }
}
