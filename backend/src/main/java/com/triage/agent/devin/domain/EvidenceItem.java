package com.triage.agent.devin.domain;

/**
 * One file the app gathered for Devin, kept on this Mac under the triage's folder.
 *
 * @param name        the file name, also its name inside the upload
 * @param kind        what it is
 * @param description one line for the user and for Devin
 * @param command     the oc command that produced it, when it came from the cluster
 * @param bytes       its size
 * @param ok          false when the command failed; the file then holds the error
 */
public record EvidenceItem(String name, Kind kind, String description, String command, long bytes, boolean ok) {

    public enum Kind {
        /** oc output: pods, events, descriptions, rollout history. */
        CLUSTER,
        /** container logs. */
        LOGS,
        /** a repository's contents, zipped. */
        REPOSITORY,
        /** a screenshot from the user. */
        IMAGE,
        /** the manifest the app writes to explain the bundle. */
        MANIFEST,
        /** a zip of other items, as it is uploaded. */
        BUNDLE
    }
}
