package com.triage.agent.devin.adapters.outbound;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;

import com.triage.agent.devin.config.DevinProperties;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import lombok.extern.slf4j.Slf4j;
import reactor.netty.http.client.HttpClient;

/**
 * Lets calls to Devin and to the token endpoint trust a company's own certificate authorities. A
 * company gateway usually has a certificate signed by an internal authority that Java does not
 * know. The extra authorities are added to Java's own; nothing is trusted less than before, and
 * certificate checking is never switched off.
 *
 * <p>The PEM file comes from {@code triage.devin.ca-file}, or else from {@code NODE_EXTRA_CA_CERTS}
 * or {@code SSL_CERT_FILE}, the variables other tools on a company machine already use.
 */
@Slf4j
final class DevinTrust {

    private DevinTrust() {
    }

    /** The PEM file whose authorities are added, or null when none is set. */
    static Path caFile(DevinProperties properties) {
        for (String candidate : new String[] {properties.caFile(), System.getenv("NODE_EXTRA_CA_CERTS"),
                System.getenv("SSL_CERT_FILE")}) {
            if (candidate == null || candidate.isBlank()) {
                continue;
            }
            Path path = Path.of(candidate.trim().replaceFirst("^~", System.getProperty("user.home")));
            if (Files.isRegularFile(path)) {
                return path;
            }
            log.warn("the CA file {} does not exist; ignoring it", path);
        }
        return null;
    }

    /** A copy of {@code builder} whose client also trusts the extra authorities, when there are any. */
    static WebClient.Builder apply(WebClient.Builder builder, DevinProperties properties) {
        WebClient.Builder copy = builder.clone();
        Path file = caFile(properties);
        if (file == null) {
            return copy;
        }
        try {
            SslContext ssl = SslContextBuilder.forClient().trustManager(trust(file)).build();
            log.info("calls to Devin also trust the certificate authorities in {}", file);
            return copy.clientConnector(new ReactorClientHttpConnector(
                    HttpClient.create().secure(spec -> spec.sslContext(ssl))));
        } catch (Exception e) {
            log.warn("could not read certificate authorities from {}: {}", file, e.toString());
            return copy;
        }
    }

    /** Java's own authorities plus every certificate in the PEM file. */
    static TrustManagerFactory trust(Path pemFile) throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int index = 0;
        TrustManagerFactory defaults = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        defaults.init((KeyStore) null);
        for (TrustManager manager : defaults.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) {
                for (X509Certificate certificate : x509.getAcceptedIssuers()) {
                    store.setCertificateEntry("java-" + index++, certificate);
                }
            }
        }
        try (InputStream in = Files.newInputStream(pemFile)) {
            for (Certificate certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                store.setCertificateEntry("extra-" + index++, certificate);
            }
        }
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory;
    }
}
