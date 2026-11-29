package com.triage.agent.bridge.domain;

/**
 * A picture that came with a prompt, as it is kept: a file in the triage folder.
 *
 * @param name     what the person's file was called, for a caption
 * @param path     where it is now, from the triage folder down, for example {@code uploads/login-error.png};
 *                 this is what the person and the agent call it by
 * @param mimeType for example {@code image/png}
 * @param bytes    its size
 */
public record SavedImage(String name, String path, String mimeType, long bytes) {
}
