package com.triage.agent.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;

/**
 * The pairing secret between this app and the Triage Bridge extension. It lives in a file only
 * the current user can read ({@code ~/.triage-agent/bridge-token}); the extension reads the same
 * file. A web page or another user on the machine cannot.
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

    // ── protocol 2: neither side ever sends the token itself ────────────────────
    //
    // The extension proves it holds the token with an HMAC over a nonce of its own, the app
    // answers with an HMAC over both nonces, and both derive a key for the session from the same
    // inputs. Whoever merely listens on the app's port learns nothing it can reuse, and a relay
    // in the middle cannot read or forge the frames that follow.

    static final String CLIENT_LABEL = "triage-bridge client v2|";
    static final String APP_LABEL = "triage-bridge app v2|";
    static final String KEY_LABEL = "triage-bridge key v2|";
    private static final Pattern NONCE = Pattern.compile("[0-9a-f]{32,128}");

    public static boolean isNonce(String candidate) {
        return candidate != null && NONCE.matcher(candidate).matches();
    }

    /** Whether {@code proofHex} is the extension's HMAC over its own nonce. Constant-time. */
    public boolean clientProofMatches(String clientNonce, String proofHex) {
        if (!isNonce(clientNonce) || proofHex == null) {
            return false;
        }
        byte[] presented;
        try {
            presented = HexFormat.of().parseHex(proofHex);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(hmac(CLIENT_LABEL + clientNonce), presented);
    }

    /** The app's answer: proof that it holds the token too, bound to both nonces. */
    public String appProof(String clientNonce, String serverNonce) {
        return HexFormat.of().formatHex(hmac(APP_LABEL + clientNonce + "|" + serverNonce));
    }

    /** The 256-bit key both sides use to seal the frames of this one connection. */
    public byte[] sessionKey(String clientNonce, String serverNonce) {
        return hmac(KEY_LABEL + clientNonce + "|" + serverNonce);
    }

    private byte[] hmac(String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(value, "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    private static void restrict(Path path, String permissions) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("could not restrict permissions on {}", path, e);
        }
    }
}
