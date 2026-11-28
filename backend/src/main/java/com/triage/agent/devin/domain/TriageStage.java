package com.triage.agent.devin.domain;

/** Where a Devin triage is, from the app's point of view. */
public enum TriageStage {
    /** Running oc commands and fetching repositories on this Mac. */
    GATHERING,
    /** Evidence is ready and the user asked to look at it before it is sent. */
    REVIEW,
    /** Uploading evidence and preparing the playbook. */
    UPLOADING,
    /** The session was created and Devin is starting. */
    STARTING,
    /** Devin is working. */
    RUNNING,
    /** Devin asked a question or is waiting for approval. */
    NEEDS_YOU,
    /** Devin went to sleep (inactivity, limits). A message wakes it. */
    SUSPENDED,
    /** Devin finished. */
    DONE,
    /** Something failed; {@code error} says what. */
    FAILED,
    /** The user stopped it. */
    CANCELLED;

    /** No further change will happen without the user. */
    public boolean settled() {
        return this == REVIEW || this == DONE || this == FAILED || this == CANCELLED || this == SUSPENDED;
    }

    /** A Devin session exists and may still change. */
    public boolean watched() {
        return this == STARTING || this == RUNNING || this == NEEDS_YOU;
    }
}
