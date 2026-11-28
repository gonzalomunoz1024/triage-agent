package com.triage.agent.devin.domain;

/**
 * One line of the Devin set-up check: whether a thing the flow depends on works from this Mac.
 *
 * @param id     stable name: settings, connect, uploads, playbooks, oc, git
 * @param title  what was checked
 * @param state  {@link #OK}, {@link #WARNING} (the flow works without it, in a lesser way), {@link #FAILED},
 *               or {@link #UNTESTED} (only trying it tells, and it has not been tried)
 * @param detail what was found and, when it is not ok, what to do
 */
public record DevinCheck(String id, String title, String state, String detail) {

    public static final String OK = "ok";
    public static final String WARNING = "warning";
    public static final String FAILED = "failed";
    public static final String UNTESTED = "untested";

    public static DevinCheck ok(String id, String title, String detail) {
        return new DevinCheck(id, title, OK, detail);
    }

    public static DevinCheck warning(String id, String title, String detail) {
        return new DevinCheck(id, title, WARNING, detail);
    }

    public static DevinCheck untested(String id, String title, String detail) {
        return new DevinCheck(id, title, UNTESTED, detail);
    }

    public static DevinCheck failed(String id, String title, String detail) {
        return new DevinCheck(id, title, FAILED, detail);
    }
}
