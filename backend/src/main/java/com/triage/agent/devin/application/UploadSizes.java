package com.triage.agent.devin.application;

/**
 * What this connection has taken and what it has refused for its size (413) since the app started.
 * No setting and no answer of the API says where a connection's upload limit lies, so the uploads
 * themselves are the only way to find out: the limit is somewhere above the largest upload that
 * went through and under the smallest that was refused.
 *
 * <p>It is kept in memory only. A limit can be raised while the app runs, so an upload that
 * contradicts what was learned before wins over it.
 */
final class UploadSizes {

    /** Each smaller copy aims at this share of the size that was last refused. */
    static final double STEP = 0.6;

    /** The largest upload that went through; 0 when none has. */
    private long taken;
    /** The smallest upload that was refused for its size. */
    private long refused = Long.MAX_VALUE;

    synchronized void took(long bytes) {
        taken = Math.max(taken, bytes);
        if (bytes >= refused) {
            // the limit was raised since that refusal
            refused = Long.MAX_VALUE;
        }
    }

    synchronized void refused(long bytes) {
        refused = Math.min(refused, bytes);
        if (bytes <= taken) {
            // the limit was lowered since that upload
            taken = 0;
        }
    }

    /**
     * The size to aim at after an upload of {@code justRefused} bytes was refused: a size this
     * connection is known to take when there is one, because a larger copy keeps more of the
     * picture; otherwise a clear step under everything it has refused. Nothing under {@code floor}
     * is tried, and the floor itself is tried last.
     *
     * @return the size in bytes, always under {@code justRefused}; 0 when nothing is left to try
     */
    synchronized long next(long justRefused, long floor) {
        long ceiling = Math.min(justRefused, refused);
        long known = taken < ceiling ? taken : 0;
        long budget = Math.max(known, (long) (ceiling * STEP));
        if (budget > floor) {
            return budget;
        }
        return justRefused > floor ? floor : 0;
    }
}
