package com.triage.agent.devin.domain;

import java.util.List;

/**
 * What one kind of command offers Devin: its part of the section of the prompt that says what the
 * person's machine can run. The prompt puts the examples of every kind in one request block and
 * lists the rules of each underneath, so a new kind of command reaches Devin without the prompt
 * being rewritten.
 *
 * @param examples command lines for the example block, as Devin would write them
 * @param rules    one paragraph: what can be asked for, how it runs, and what waits for the person
 */
public record RelayOffer(List<String> examples, String rules) {

    public RelayOffer {
        examples = examples == null ? List.of() : List.copyOf(examples);
        rules = rules == null ? "" : rules.strip();
    }

    /** Read-only oc commands in the triage's own namespace and cluster. */
    public static RelayOffer readOnlyOc() {
        return new RelayOffer(
                List.of("oc logs <pod> -c <container> --previous --tail 500", "oc get configmap <name> -o yaml"),
                "Read-only oc commands, for what the cluster shows. Allowed: get, describe, logs, events, top, "
                        + "rollout status, rollout history, auth can-i, api-resources, explain. Write each as one "
                        + "plain oc command: no pipes or shell syntax, no exec or rsh, no changes, and no contents "
                        + "of secrets. The namespace and cluster are added for you, so leave -n and --context out "
                        + "unless you need another namespace. Logs come only from the pods of the workloads listed "
                        + "under \"Where it shows\": the namespace may hold other teams' pods, so logs of any other "
                        + "pod, and anything outside that namespace, wait for the person to approve.");
    }
}
