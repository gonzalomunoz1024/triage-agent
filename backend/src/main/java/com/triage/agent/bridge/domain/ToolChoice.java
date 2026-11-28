package com.triage.agent.bridge.domain;

/**
 * One tool of a toolset the person can switch on or off before sending a prompt.
 *
 * @param approval {@link ToolRisk#NONE} when calls to it run straight away, {@link ToolRisk#ASK}
 *                 when they wait for approval
 * @param selected whether it is offered when the person has not chosen for themselves
 */
public record ToolChoice(String name, String description, String source, String approval, boolean selected) {
}
