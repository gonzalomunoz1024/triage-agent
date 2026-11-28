package com.triage.agent.bridge.ports.outbound;

import java.util.List;
import java.util.Optional;

import com.triage.agent.bridge.domain.SavedSession;
import com.triage.agent.bridge.domain.SessionSummary;

/**
 * Where sessions are kept between starts of the app. Every call may block on the disk, so none
 * of them belongs on a thread that serves requests.
 */
public interface SessionStorePort {

    /** Keeps the session, in place of what was kept under its id before. */
    void save(SavedSession session);

    /** The session, or empty when none is kept under that id or it can no longer be read. */
    Optional<SavedSession> load(String id);

    /** Every session that is kept, in no particular order. */
    List<SessionSummary> list();

    /** @return false when nothing was kept under that id */
    boolean delete(String id);

    /** Where they are kept, in words for the person; null when they are not kept at all. */
    String place();

    /** Keeps nothing: sessions last as long as the app runs. */
    SessionStorePort NONE = new SessionStorePort() {
        @Override
        public void save(SavedSession session) {
        }

        @Override
        public Optional<SavedSession> load(String id) {
            return Optional.empty();
        }

        @Override
        public List<SessionSummary> list() {
            return List.of();
        }

        @Override
        public boolean delete(String id) {
            return false;
        }

        @Override
        public String place() {
            return null;
        }
    };
}
