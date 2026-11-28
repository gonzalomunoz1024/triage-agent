package com.triage.agent.devin.domain;

/**
 * A file uploaded to Devin for this triage.
 *
 * @param name the file name Devin sees
 * @param url  what Devin returned for it; passed to the session as an attachment URL
 */
public record Attachment(String name, String url, long bytes) {
}
