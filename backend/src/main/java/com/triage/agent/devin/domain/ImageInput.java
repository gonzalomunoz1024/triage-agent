package com.triage.agent.devin.domain;

/**
 * A screenshot the user attached to the issue.
 *
 * @param name    the file name
 * @param dataUrl {@code data:image/png;base64,...}; dropped once the image is saved as evidence
 */
public record ImageInput(String name, String dataUrl) {
}
