package com.triage.agent.bridge.domain;

/**
 * A picture as an agent is handed it: a file on this machine, which the agent's side reads and
 * shows to its model when the model takes pictures.
 *
 * @param path     the file's full path
 * @param mimeType for example {@code image/png}
 * @param name     what the model was told it is called, from the triage folder down
 */
public record ImageRef(String path, String mimeType, String name) {
}
