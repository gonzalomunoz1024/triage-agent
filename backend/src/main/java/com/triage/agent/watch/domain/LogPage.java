package com.triage.agent.watch.domain;

import java.util.List;

/**
 * A stretch of what a watch's pods logged, from the buffer the app keeps in memory.
 *
 * @param last the number of the newest line in the buffer; ask for the lines after it to get what comes next
 * @param pods the pods that have lines in the buffer, for a filter
 */
public record LogPage(List<LogLine> lines, long last, List<String> pods) {
}
