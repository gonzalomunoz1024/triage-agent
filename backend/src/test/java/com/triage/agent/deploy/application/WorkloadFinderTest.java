package com.triage.agent.deploy.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.deploy.ports.outbound.HelmPort;

class WorkloadFinderTest {

    private static final String VALUES = "k8s-cd/releases/test/uat/east/values.yaml";

    @TempDir
    Path repo;

    @BeforeEach
    void chart() throws IOException {
        write("k8s-cd/charts/Chart.yaml", "apiVersion: v2\nname: common-app\nversion: 1.0.0\n");
        write("k8s-cd/charts/values.yaml", "app:\n  name: base-name\nreplicas: 2\n");
        write(VALUES, "namespace: tap-uat\nclusterURL: east.example.test\napp:\n  name: studio-bff\n");
    }

    @Test
    void takesTheNamesHelmRenders() {
        List<String> asked = new ArrayList<>();
        HelmPort helm = (chart, values, release) -> {
            asked.add(release + " " + chart.getFileName() + " " + values.getFileName());
            return Optional.of("""
                    ---
                    apiVersion: v1
                    kind: Service
                    metadata:
                      name: studio-bff
                    ---
                    apiVersion: apps/v1
                    kind: Deployment
                    metadata:
                      name: studio-bff
                      namespace: tap-uat
                    ---
                    apiVersion: apps/v1
                    kind: StatefulSet
                    metadata:
                      name: studio-bff-cache
                    """);
        };

        WorkloadFinder.Found found = new WorkloadFinder(helm).find(repo, VALUES, "studio-bff");

        assertThat(found.workloads()).containsExactly("deployment/studio-bff", "statefulset/studio-bff-cache");
        assertThat(found.how()).isEqualTo("rendered with helm template");
        assertThat(asked).containsExactly("studio-bff charts values.yaml");
    }

    @Test
    void readsTheTemplateWhenHelmIsMissing() throws IOException {
        write("k8s-cd/charts/templates/common/deployment.yaml", """
                {{- if .Values.enabled | default true }}
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: {{ .Values.app.name }}
                  labels:
                    app: {{ .Values.app.name }}
                spec:
                  replicas: {{ .Values.replicas }}
                {{- end }}
                """);
        write("k8s-cd/charts/templates/common/service.yaml", "kind: Service\nmetadata:\n  name: {{ .Values.app.name }}\n");

        WorkloadFinder.Found found = new WorkloadFinder(HelmPort.NONE).find(repo, VALUES, "studio-bff");

        // the release's values win over the chart's own
        assertThat(found.workloads()).containsExactly("deployment/studio-bff");
        assertThat(found.how()).contains("read from the chart's templates", VALUES);
    }

    @Test
    void followsTheChartsOwnNameHelper() throws IOException {
        write("k8s-cd/charts/templates/_helpers.tpl", """
                {{- define "app.fullname" -}}
                {{ .Values.app.name | trunc 63 | trimSuffix "-" }}
                {{- end }}
                """);
        write("k8s-cd/charts/templates/deployment.yaml", """
                kind: Deployment
                metadata:
                  name: {{ include "app.fullname" . }}-worker
                """);

        assertThat(new WorkloadFinder(HelmPort.NONE).find(repo, VALUES, "studio-bff").workloads())
                .containsExactly("deployment/studio-bff-worker");
    }

    @Test
    void fallsBackToTheHelmCreateFullnameRule() throws IOException {
        write("k8s-cd/charts/templates/deployment.yaml", """
                kind: Deployment
                metadata:
                  name: {{ include "common-app.fullname" . }}
                """);
        write("k8s-cd/charts/templates/_helpers.tpl", """
                {{- define "common-app.fullname" -}}
                {{- if .Values.fullnameOverride }}{{ .Values.fullnameOverride }}{{- else }}x{{- end }}
                {{- end }}
                """);

        // the helper has an if, so the standard rule is used: release name plus chart name
        assertThat(new WorkloadFinder(HelmPort.NONE).find(repo, VALUES, "studio-bff").workloads())
                .containsExactly("deployment/studio-bff-common-app");
    }

    @Test
    void guessesFromTheValuesWhenTheTemplateCannotBeFollowed() throws IOException {
        write("k8s-cd/charts/templates/deployment.yaml", """
                kind: Deployment
                metadata:
                  name: {{ printf "%s-%s" .Release.Name .Values.suffix }}
                """);
        write(VALUES, "namespace: tap-uat\nname: studio-bff-api\n");

        WorkloadFinder.Found found = new WorkloadFinder(HelmPort.NONE).find(repo, VALUES, "studio-bff");

        // a bare name: the collector asks the cluster which kind it is, and whether it exists
        assertThat(found.workloads()).containsExactly("studio-bff-api");
        assertThat(found.how()).contains("guessed");
    }

    @Test
    void saysSoWhenThereIsNoChart() {
        Path empty = repo.resolve("nothing");
        assertThat(new WorkloadFinder(HelmPort.NONE).find(empty, VALUES, "studio-bff").workloads()).isEmpty();
    }

    @Test
    void ignoresNamesThatCannotBeKubernetesNames() {
        assertThat(WorkloadFinder.fromManifests("kind: Deployment\nmetadata:\n  name: \"bad name; rm\"\n")).isEmpty();
    }

    private void write(String path, String text) throws IOException {
        Path file = repo.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
