package com.triage.agent.watch.ports.outbound;

import java.util.List;

import com.triage.agent.watch.domain.Signal;
import com.triage.agent.watch.domain.Watch;

/**
 * Where watches and their signals are kept between starts of the app. Every call may block on the
 * disk, so none of them belongs on a thread that serves requests.
 */
public interface WatchStorePort {

    /** Everything that is kept. */
    record Kept(List<Watch> watches, List<Signal> signals) {

        public static final Kept NOTHING = new Kept(List.of(), List.of());

        public Kept {
            watches = watches == null ? List.of() : List.copyOf(watches);
            signals = signals == null ? List.of() : List.copyOf(signals);
        }
    }

    /** What was kept last; nothing when nothing was, or when it can no longer be read. */
    Kept load();

    /** Keeps this in place of what was kept before. */
    void save(Kept kept);
}
