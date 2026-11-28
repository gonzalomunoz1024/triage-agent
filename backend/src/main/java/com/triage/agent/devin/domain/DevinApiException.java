package com.triage.agent.devin.domain;

/**
 * A call to Devin failed.
 *
 * @param status the HTTP status, or 0 when Devin could not be reached
 */
public class DevinApiException extends RuntimeException {

    private final int status;

    public DevinApiException(int status, String message) {
        super(message);
        this.status = status;
    }

    public DevinApiException(int status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public int status() {
        return status;
    }

    /** Worth trying again later: Devin was unreachable, busy or had an internal error. */
    public boolean transientFailure() {
        return status == 0 || status == 408 || status == 429 || status >= 500;
    }

    public boolean unauthorized() {
        return status == 401 || status == 403;
    }
}
