package com.triage.agent.devin.domain;

import java.util.List;
import java.util.Map;

/** What the app sends to create a session. Null fields are left out of the request. */
public record NewSession(String prompt, List<String> repos, String title, List<String> tags, Integer maxAcuLimit,
        String playbookId, List<String> attachmentUrls, Map<String, Object> structuredOutputSchema,
        String devinMode) {
}
