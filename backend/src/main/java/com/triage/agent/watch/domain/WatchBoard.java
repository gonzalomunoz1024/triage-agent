package com.triage.agent.watch.domain;

import java.util.List;

/**
 * Everything the monitoring page shows.
 *
 * @param enabled     false when watching is switched off in the settings: watches are kept but not looked at
 * @param pollSeconds how often each watch looks
 * @param signals     open ones first, the loudest and latest at the top
 * @param attention   how many signals are open and at least a warning, for the badge
 */
public record WatchBoard(boolean enabled, long pollSeconds, List<WatchView> watches, List<Signal> signals,
        int attention) {
}
