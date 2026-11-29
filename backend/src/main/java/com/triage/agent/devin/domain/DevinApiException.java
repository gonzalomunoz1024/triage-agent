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

    /**
     * The connection was closed while the request was going out. A gateway that finds a body too
     * large often does that instead of answering 413, so for an upload it means the same thing.
     * Not being able to connect at all, a name that does not resolve and a timeout are not this.
     */
    public boolean cutOff() {
        if (status != 0) {
            return false;
        }
        Throwable cause = getCause();
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            String message = String.valueOf(cause.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (cause.getClass().getSimpleName().equals("PrematureCloseException")
                    || cause instanceof java.io.IOException && (message.contains("connection reset")
                            || message.contains("broken pipe") || message.contains("connection closed")
                            || message.contains("prematurely closed"))) {
                return true;
            }
        }
        return false;
    }
}
