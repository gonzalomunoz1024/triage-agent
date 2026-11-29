package com.triage.agent.deploy.domain;

/**
 * One environment a deploy repository releases to, read from
 * {@code k8s-cd/releases/<group>/<env>/<infra>/values.yaml}.
 *
 * @param group      the environment group, for example {@code test}
 * @param env        the environment, for example {@code uat}
 * @param infra      the infrastructure the release goes to
 * @param namespace  the file's top-level {@code namespace}; null when it has none
 * @param clusterUrl the file's top-level {@code clusterURL}; null when it has none
 * @param valuesFile the file's path inside the repository
 * @param context    the oc login on this Mac whose server is that cluster; null when there is none
 */
public record DeployEnvironment(String group, String env, String infra, String namespace, String clusterUrl,
        String valuesFile, String context) {

    public String label() {
        return group + " / " + env + " / " + infra;
    }

    public DeployEnvironment withContext(String matched) {
        return new DeployEnvironment(group, env, infra, namespace, clusterUrl, valuesFile, matched);
    }
}
