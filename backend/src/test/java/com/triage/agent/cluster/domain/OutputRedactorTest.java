package com.triage.agent.cluster.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class OutputRedactorTest {

    @Test
    void masksTokens() {
        assertThat(OutputRedactor.redact("token sha256~AbCdEfGhIjKlMnOpQrStUvWxYz012345 used"))
                .isEqualTo("token sha256~[redacted] used");
        assertThat(OutputRedactor.redact("Authorization: Bearer abcdefghijklmnopqrstuvwxyz.123"))
                .isEqualTo("Authorization: Bearer [redacted]");
        assertThat(OutputRedactor.redact("jwt eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJzeXN0ZW0ifQ.c2lnbmF0dXJlMTIz end"))
                .isEqualTo("jwt [redacted] end");
    }

    @Test
    void masksPrivateKeysAndUrlPasswords() {
        String key = "-----BEGIN RSA PRIVATE KEY-----\nMIIEow\nAAAA\n-----END RSA PRIVATE KEY-----";
        assertThat(OutputRedactor.redact("before\n" + key + "\nafter")).isEqualTo("before\n[redacted]\nafter");
        assertThat(OutputRedactor.redact("jdbc url postgres://app:s3cr3t!@db.internal:5432/app"))
                .isEqualTo("jdbc url postgres://app:[redacted]@db.internal:5432/app");
    }

    @Test
    void masksAssignmentsAndQuotedKeys() {
        assertThat(OutputRedactor.redact("starting with DB_PASSWORD=hunter2hunter and PORT=8080"))
                .isEqualTo("starting with DB_PASSWORD=[redacted] and PORT=8080");
        assertThat(OutputRedactor.redact("{\"user\":\"app\",\"apiKey\":\"abc123def\"}"))
                .isEqualTo("{\"user\":\"app\",\"apiKey\":\"[redacted]\"}");
        assertThat(OutputRedactor.redact("  client-secret: abcd1234\n  port: 8080"))
                .isEqualTo("  client-secret: [redacted]\n  port: 8080");
    }

    @Test
    void masksEnvValuesInPodSpecs() {
        String yaml = """
                    env:
                    - name: DB_PASSWORD
                      value: hunter2
                    - name: LOG_LEVEL
                      value: debug
                """;
        assertThat(OutputRedactor.redact(yaml)).contains("value: [redacted]").contains("value: debug")
                .doesNotContain("hunter2");

        String json = "{\"name\": \"API_TOKEN\", \"value\": \"abc\"}, {\"name\": \"MODE\", \"value\": \"fast\"}";
        assertThat(OutputRedactor.redact(json)).contains("\"value\": \"[redacted]\"").contains("\"value\": \"fast\"");

        String described = "      DB_PASSWORD:  <set to the key 'password' in secret 'db'>  Optional: false\n"
                + "      API_TOKEN:    abc123secret";
        assertThat(OutputRedactor.redact(described)).contains("<set to the key 'password' in secret 'db'>")
                .contains("API_TOKEN:    [redacted]");
    }

    @Test
    void leavesOrdinaryOutputReadable() {
        String table = """
                NAME                    TYPE                                  DATA   AGE
                builder-token-x7k2p     kubernetes.io/service-account-token   4      10d
                db-credentials          Opaque                                2      3d""";
        assertThat(OutputRedactor.redact(table)).isEqualTo(table);

        String log = "10:41 ERROR AuthClient - failed to refresh token: connection refused (attempt 3)";
        assertThat(OutputRedactor.redact(log)).isEqualTo(log);

        String spec = "        secretKeyRef:\n          name: db-credentials\n          key: password\n"
                + "      tokenExpirationSeconds: 3607\n      DB_PASSWORD_FILE=/run/secrets/db";
        assertThat(OutputRedactor.redact(spec)).isEqualTo(spec);
    }

    @Test
    void toleratesEmptyInput() {
        assertThat(OutputRedactor.redact(null)).isNull();
        assertThat(OutputRedactor.redact("")).isEmpty();
    }
}
