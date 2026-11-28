package com.triage.agent.devin.domain;

import java.util.List;

/** One page of session messages, oldest first, and the cursor for the next. */
public record MessagePage(List<DevinMessage> items, boolean hasNextPage, String endCursor) {
}
