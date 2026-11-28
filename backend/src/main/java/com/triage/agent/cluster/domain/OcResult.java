package com.triage.agent.cluster.domain;

/**
 * What one {@code oc} process produced.
 *
 * @param exitCode  the process exit code, or -1 when it did not finish
 * @param timedOut  the process was stopped because it ran too long
 * @param truncated more output was produced than was kept
 */
public record OcResult(int exitCode, String stdout, String stderr, boolean timedOut, boolean truncated) {

    public boolean succeeded() {
        return exitCode == 0 && !timedOut;
    }
}
