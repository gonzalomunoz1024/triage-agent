package com.triage.agent.bridge.domain;

/**
 * One prompt from the UI.
 *
 * @param modelId    exact model id to use, or null to let the extension choose
 * @param structured ask for the JSON answer contract and parse it
 * @param offerTools let the model call the app's toolbelt
 */
public record PromptRequest(String prompt, String modelId, boolean structured, boolean offerTools) {
}
