package com.triage.agent.bridge.domain;

/**
 * A picture the person dropped, pasted or picked in the prompt box, as it arrives with a prompt.
 *
 * @param name    the file's name where the person had it; a pasted picture may have none worth keeping
 * @param dataUrl {@code data:image/png;base64,...}; never kept, the picture is saved as a file
 */
public record ImageUpload(String name, String dataUrl) {
}
