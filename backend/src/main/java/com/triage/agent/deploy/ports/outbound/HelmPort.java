package com.triage.agent.deploy.ports.outbound;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Renders a Helm chart on this machine with {@code helm template}. Nothing is sent to a cluster:
 * template rendering is local.
 */
public interface HelmPort {

    /** Helm is not installed: the chart is read instead. */
    HelmPort NONE = (chart, values, release) -> Optional.empty();

    /**
     * @return the rendered manifests, or empty when helm is missing or could not render the chart
     */
    Optional<String> template(Path chart, Path valuesFile, String releaseName);
}
