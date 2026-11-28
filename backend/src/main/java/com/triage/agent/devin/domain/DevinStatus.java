package com.triage.agent.devin.domain;

/**
 * Whether the app can talk to Devin.
 *
 * @param configured the settings needed are present
 * @param problem    what to fix, in words the user can act on; null when all is well
 * @param apiHost    the host calls go to (no path, no credentials)
 * @param auth       {@code oauth}, {@code token}, or null
 * @param reachable  null when not checked; otherwise whether an authenticated call worked
 */
public record DevinStatus(boolean configured, String problem, String apiHost, String orgId, String auth,
        Boolean reachable) {
}
