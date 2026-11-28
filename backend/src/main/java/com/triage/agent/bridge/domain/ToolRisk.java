package com.triage.agent.bridge.domain;

/**
 * Whether a tool call may run without the person saying yes.
 *
 * @param level  {@link #NONE}: runs straight away. {@link #ASK}: needs approval, which auto-run
 *               gives. {@link #ALWAYS_ASK}: needs the person's own approval even with auto-run on.
 * @param reason one short sentence shown next to the Approve button; null for {@link #NONE}
 */
public record ToolRisk(String level, String reason) {

    public static final String NONE = "none";
    public static final String ASK = "ask";
    public static final String ALWAYS_ASK = "always_ask";

    private static final ToolRisk NO_RISK = new ToolRisk(NONE, null);

    public static ToolRisk none() {
        return NO_RISK;
    }

    public static ToolRisk ask(String reason) {
        return new ToolRisk(ASK, reason);
    }

    public static ToolRisk alwaysAsk(String reason) {
        return new ToolRisk(ALWAYS_ASK, reason);
    }

    public boolean needsApproval() {
        return !NONE.equals(level);
    }
}
