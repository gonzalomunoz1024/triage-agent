package com.triage.agent.devin.adapters.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.web.reactive.function.client.WebClient;

import com.triage.agent.devin.config.DevinProperties;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

/**
 * A company gateway usually has a certificate from an internal authority. This starts a real HTTPS
 * server with a certificate Java does not know, made on the spot with the JDK's keytool, so no key
 * is kept in the repository.
 */
class DevinTrustTest {

    private static final String PASSWORD = "changeit";

    @TempDir
    Path dir;

    private static DevinProperties properties(String caFile) {
        return new DevinProperties("https://devin.example", "org-1", "tok", null, null, null, null, null, null, 0, null,
                null, caFile, null);
    }

    private void keytool(Object... args) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "keytool").toString());
        for (Object arg : args) {
            command.add(arg.toString());
        }
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
    }

    @Test
    void trustsACompanyAuthorityOnTopOfJavasOwnAndExplainsWhenItIsMissing() throws Exception {
        Path keystore = dir.resolve("gateway.p12");
        Path pem = dir.resolve("company-ca.pem");
        keytool("-genkeypair", "-alias", "gateway", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname",
                "CN=localhost", "-ext", "san=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12", "-keystore", keystore,
                "-storepass", PASSWORD, "-keypass", PASSWORD);
        keytool("-exportcert", "-rfc", "-alias", "gateway", "-keystore", keystore, "-storepass", PASSWORD, "-file",
                pem);

        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            store.load(in, PASSWORD.toCharArray());
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASSWORD.toCharArray());
        SslContext serverSsl = SslContextBuilder.forServer(keys).build();
        DisposableServer server = HttpServer.create().host("127.0.0.1").port(0)
                .secure(spec -> spec.sslContext(serverSsl))
                .route(routes -> routes.get("/ping", (request, response) -> response.sendString(Mono.just("pong"))))
                .bindNow();
        try {
            String url = "https://127.0.0.1:" + server.port() + "/ping";

            // without the authority the call is refused, and the reason names the setting to use
            WebClient plain = DevinTrust.apply(WebClient.builder(), properties(null)).build();
            assertThatThrownBy(() -> plain.get().uri(url).retrieve().bodyToMono(String.class).block())
                    .satisfies(error -> assertThat(DevinHttpAdapter.connectionProblem(
                            NestedExceptionUtils.getMostSpecificCause(error))).contains("triage.devin.ca-file"));

            // with it the same call works
            WebClient trusting = DevinTrust.apply(WebClient.builder(), properties(pem.toString())).build();
            assertThat(trusting.get().uri(url).retrieve().bodyToMono(String.class).block()).isEqualTo("pong");
        } finally {
            server.disposeNow();
        }

        // the extra authority is added to Java's own: nothing that was trusted stops being trusted
        X509TrustManager manager = (X509TrustManager) DevinTrust.trust(pem).getTrustManagers()[0];
        assertThat(manager.getAcceptedIssuers().length).isGreaterThan(10);
        assertThat(manager.getAcceptedIssuers()).anySatisfy(certificate -> assertThat(
                certificate.getSubjectX500Principal().getName()).isEqualTo("CN=localhost"));
    }

    @Test
    void aFileThatDoesNotExistIsIgnored() {
        Path found = DevinTrust.caFile(properties(dir.resolve("missing.pem").toString()));

        // nothing from the setting; an environment variable may still name one on this machine
        assertThat(found == null || !found.equals(dir.resolve("missing.pem"))).isTrue();
        assertThat(DevinTrust.apply(WebClient.builder(), properties(dir.resolve("missing.pem").toString())))
                .isNotNull();
    }
}
