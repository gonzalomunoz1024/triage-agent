package com.triage.agent.devin.domain;

/**
 * Whether the app can talk to Devin.
 *
 * @param configured the settings needed are present
 * @param problem    what to fix, in words the user can act on; null when all is well
 * @param apiHost    the host calls go to (no path, no credentials)
 * @param auth       {@code oauth}, {@code token}, or null
 * @param reachable  null when not checked; otherwise whether an authenticated call worked
 * @param standIn    calls go to this Mac itself, so this is a test against a stand-in, not Devin
 * @param mode       the Devin mode sessions start in unless the user picks another; null for Devin's default
 * @param shellCommands Devin may ask this Mac to run commands in a shell, not only read-only oc commands
 */
public record DevinStatus(boolean configured, String problem, String apiHost, String orgId, String auth,
        Boolean reachable, boolean standIn, String mode, boolean shellCommands) {

    public DevinStatus withReachable(boolean answer, String problemNow) {
        return new DevinStatus(configured, problemNow, apiHost, orgId, auth, answer, standIn, mode, shellCommands);
    }
}
