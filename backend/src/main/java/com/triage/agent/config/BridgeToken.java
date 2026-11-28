package com.triage.agent.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * The pairing secret between this app and the Triage Bridge extension. It lives in a file only
 * the current user can read ({@code ~/.triage-agent/bridge-token}); the extension reads the same
 * file and presents it when it connects. A web page or another user on the machine cannot.
 */
@Slf4j
@Component
public class BridgeToken {

    private static final int MIN_LENGTH = 32;

    private final Path file;
    private final byte[] value;

    public BridgeToken(@Value("${triage.home:${user.home}/.triage-agent}") String home) throws IOException {
        Path dir = Path.of(home);
        Files.createDirectories(dir);
        restrict(dir, "rwx------");
        this.file = dir.resolve("bridge-token");

        String token = Files.isRegularFile(file) ? Files.readString(file).trim() : "";
        if (token.length() < MIN_LENGTH) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            token = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            Files.writeString(file, token + "\n");
            log.info("created bridge pairing token at {}", file);
        }
        restrict(file, "rw-------");
        this.value = token.getBytes(StandardCharsets.UTF_8);
    }

    public Path file() {
        return file;
    }

    /** Constant-time comparison, so the token cannot be guessed byte by byte from timing. */
    public boolean matches(String presented) {
        return presented != null && MessageDigest.isEqual(value, presented.getBytes(StandardCharsets.UTF_8));
    }

    private static void restrict(Path path, String permissions) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("could not restrict permissions on {}", path, e);
        }
    }
}
