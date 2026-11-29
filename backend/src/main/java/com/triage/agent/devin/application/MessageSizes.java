package com.triage.agent.devin.application;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.triage.agent.devin.domain.DevinApiException;

/**
 * How long one message to Devin may be, as far as its answers have told since the app started. It
 * starts at the configured size. When Devin refuses a message for its length, the size goes down to
 * under what Devin named, or to a clear step under the message it refused when it named nothing,
 * and stays there: later messages are cut to it before they are sent.
 *
 * <p>It is kept in memory only, like {@link UploadSizes}.
 */
final class MessageSizes {

    /** Nothing shorter than this is tried: a refusal of so short a message is not about its length. */
    static final int FLOOR = 2_000;
    private static final Pattern TOO_LONG = Pattern.compile(
            "too long|too large|too big|less than [0-9][0-9,.]* ?char|at most [0-9][0-9,.]* ?char|"
                    + "max(imum)? (message )?(length|size)|limit exceeded", Pattern.CASE_INSENSITIVE);
    private static final Pattern STATED = Pattern.compile("([0-9][0-9,.]{2,}) ?(characters|chars)",
            Pattern.CASE_INSENSITIVE);

    private int limit;

    MessageSizes(int start) {
        limit = Math.max(FLOOR, start);
    }

    /** The most characters to put in one message. */
    synchronized int limit() {
        return limit;
    }

    /** Whether Devin, or the gateway in front of it, refused a message because of its length. */
    static boolean tooLong(Throwable error) {
        if (!(error instanceof DevinApiException api)) {
            return false;
        }
        if (api.status() == 413) {
            return true;
        }
        return (api.status() == 400 || api.status() == 422) && api.getMessage() != null
                && TOO_LONG.matcher(api.getMessage()).find();
    }

    /**
     * Takes in that a message of {@code length} characters was refused for its length.
     *
     * @param answer what Devin said, which usually names its limit
     * @return whether a shorter message is left to try
     */
    synchronized boolean refused(int length, String answer) {
        int stated = stated(answer);
        // a little under what Devin names: it may count characters another way than this app does
        int target = stated > 0 ? (int) (stated * 0.9) : 0;
        if (target <= 0 || target >= length) {
            // no number, or one this message was already under
            target = (int) (length * 0.6);
        }
        limit = Math.max(FLOOR, Math.min(limit, target));
        return limit < length;
    }

    /** The number of characters an answer names, or 0. */
    static int stated(String answer) {
        if (answer == null) {
            return 0;
        }
        Matcher matcher = STATED.matcher(answer);
        if (!matcher.find()) {
            return 0;
        }
        String digits = matcher.group(1).replaceAll("[^0-9]", "");
        return digits.isEmpty() || digits.length() > 8 ? 0 : Integer.parseInt(digits);
    }
}
