package com.triage.agent.devin.domain;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A file uploaded to Devin for this triage.
 *
 * @param name   the name of the gathered file it is
 * @param url    what Devin returned for it; passed to the session as an attachment URL
 * @param bytes  the size of what was uploaded
 * @param sentAs the file name Devin has it under when that is not {@code name}: a picture this connection
 *               took only as a smaller copy. Null, and then not saved, when the file was uploaded as it is
 */
public record Attachment(String name, String url, long bytes,
        @JsonInclude(JsonInclude.Include.NON_NULL) String sentAs) {

    /** A file uploaded as it is. */
    public Attachment(String name, String url, long bytes) {
        this(name, url, bytes, null);
    }
}
