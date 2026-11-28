package com.triage.agent.bridge.adapters.outbound;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Seals the frames of one bridge connection with AES-256-GCM, so that only the two processes that
 * hold the pairing token can read or write them. Mirrored in {@code triage-bridge/src/sealedChannel.ts}.
 *
 * <p>A frame is {@code base64(nonce || ciphertext || tag)}. The 12-byte nonce is a direction tag
 * followed by a counter, and the same text is bound in as associated data, so a frame that is
 * altered, replayed, reordered or sent back the other way fails to open. The key is fresh for
 * every connection, which makes a counter safe to use as the nonce.
 */
final class SealedChannel {

    private static final int TAG_BITS = 128;
    private static final byte[] FROM_APP = "s2c:".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FROM_BRIDGE = "c2s:".getBytes(StandardCharsets.US_ASCII);

    private final SecretKeySpec key;
    private final byte[] sendTag;
    private final byte[] receiveTag;
    private long sent;
    private long received;

    private SealedChannel(byte[] key, byte[] sendTag, byte[] receiveTag) {
        this.key = new SecretKeySpec(key, "AES");
        this.sendTag = sendTag;
        this.receiveTag = receiveTag;
    }

    /** The app's end of the channel. */
    static SealedChannel forApp(byte[] key) {
        return new SealedChannel(key, FROM_APP, FROM_BRIDGE);
    }

    /** The extension's end; used by tests to play the other side. */
    static SealedChannel forBridge(byte[] key) {
        return new SealedChannel(key, FROM_BRIDGE, FROM_APP);
    }

    synchronized String seal(String plaintext) {
        try {
            byte[] nonce = nonce(sendTag, sent++);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(nonce);
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + sealed.length)
                    .put(nonce).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("could not seal a bridge frame", e);
        }
    }

    /** @throws GeneralSecurityException when the frame is not the next one the other side sealed */
    synchronized String open(String frame) throws GeneralSecurityException {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(frame);
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("frame is not base64");
        }
        byte[] expected = nonce(receiveTag, received);
        if (bytes.length < expected.length + TAG_BITS / 8
                || !java.security.MessageDigest.isEqual(expected, java.util.Arrays.copyOf(bytes, expected.length))) {
            throw new GeneralSecurityException("frame is out of order or from the wrong side");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, expected));
        cipher.updateAAD(expected);
        byte[] plaintext = cipher.doFinal(bytes, expected.length, bytes.length - expected.length);
        received++;
        return new String(plaintext, StandardCharsets.UTF_8);
    }

    private static byte[] nonce(byte[] directionTag, long counter) {
        return ByteBuffer.allocate(12).put(directionTag).putLong(counter).array();
    }
}
