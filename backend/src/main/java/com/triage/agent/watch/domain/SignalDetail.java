package com.triage.agent.watch.domain;

/**
 * A signal with what a session about it starts from.
 *
 * @param prompt the message to open the session with: what was seen, where, and the lines that show it
 */
public record SignalDetail(Signal signal, WatchView watch, String prompt) {
}
