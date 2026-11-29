package com.triage.agent.watch.ports.inbound;

import com.triage.agent.watch.domain.LogPage;
import com.triage.agent.watch.domain.Signal;
import com.triage.agent.watch.domain.SignalDetail;
import com.triage.agent.watch.domain.WatchBoard;
import com.triage.agent.watch.domain.WatchRequest;
import com.triage.agent.watch.domain.WatchView;

import reactor.core.publisher.Mono;

/**
 * Log monitoring: the namespaces the app keeps an eye on and the trouble it found in them. Where a
 * watch or a signal is named by an id that does not exist, the call errors with
 * {@link java.util.NoSuchElementException}.
 */
public interface WatchInboundPort {

    /** Every watch with how its last look went, and every signal. */
    Mono<WatchBoard> board();

    /**
     * Starts a watch and looks once straight away.
     *
     * @return errors with IllegalArgumentException, in words for the person, when it cannot be watched
     */
    Mono<WatchView> add(WatchRequest request);

    /** Stops a watch and forgets its signals and its log lines. */
    Mono<Void> remove(String id);

    Mono<WatchView> pause(String id, boolean paused);

    /** Looks now instead of at the next turn. Answers when the look has ended. */
    Mono<WatchView> check(String id);

    /** A signal with the message a session about it starts from. */
    Mono<SignalDetail> signal(String id);

    /**
     * Sets where a signal stands.
     *
     * @param state   {@code open}, {@code triaged} or {@code dismissed}
     * @param session the session started from it, kept with {@code triaged}
     */
    Mono<Signal> mark(String id, String state, String session);

    /**
     * What the watch's pods logged lately.
     *
     * @param after only lines numbered higher than this; 0 for everything that is kept
     * @param pod   only this pod's lines; null for every pod
     */
    Mono<LogPage> logs(String watchId, long after, String pod);
}
