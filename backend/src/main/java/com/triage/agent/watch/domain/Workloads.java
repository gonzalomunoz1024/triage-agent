package com.triage.agent.watch.domain;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tells which workload a pod belongs to from its name alone, so that the pods of one deployment
 * count as one thing. It is a reading of the names Kubernetes generates, not a lookup: a pod whose
 * name follows none of the shapes is its own workload.
 */
public final class Workloads {

    /** The letters and digits Kubernetes draws generated suffixes from: no vowels, no 0, 1 or 3. */
    private static final String RANDOM = "[bcdfghjklmnpqrstvwxz2456789]";

    /** {@code checkout-7d9f8b6c5-x2x7q}: a deployment's replica set hash, then the pod's own suffix. */
    private static final Pattern DEPLOYMENT = Pattern.compile("^(.+)-" + RANDOM + "{6,10}-" + RANDOM + "{5}$");
    /** {@code checkout-12-x2x7q}: a deployment config's rollout number, then the pod's own suffix. */
    private static final Pattern DEPLOYMENT_CONFIG = Pattern.compile("^(.+)-\\d+-" + RANDOM + "{5}$");
    /** {@code node-exporter-x2x7q}: a daemon set or a job. */
    private static final Pattern GENERATED = Pattern.compile("^(.+)-" + RANDOM + "{5}$");
    /** {@code kafka-0}: a stateful set. */
    private static final Pattern STATEFUL = Pattern.compile("^(.+)-\\d+$");

    private Workloads() {
    }

    public static String of(String pod) {
        if (pod == null || pod.isEmpty()) {
            return "";
        }
        for (Pattern shape : new Pattern[] { DEPLOYMENT_CONFIG, DEPLOYMENT, GENERATED, STATEFUL }) {
            Matcher matcher = shape.matcher(pod);
            if (matcher.matches()) {
                return matcher.group(1);
            }
        }
        return pod;
    }
}
