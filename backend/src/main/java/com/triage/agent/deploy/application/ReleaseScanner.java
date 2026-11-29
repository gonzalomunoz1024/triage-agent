package com.triage.agent.deploy.application;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.triage.agent.deploy.domain.DeployEnvironment;

/**
 * Reads the environments out of a deploy repository's checkout, so the user picks "test / uat"
 * instead of typing a namespace and finding the right cluster login. Only the two top-level keys
 * {@code namespace} and {@code clusterURL} are read from each release's values file.
 */
public final class ReleaseScanner {

    public static final String RELEASES = "k8s-cd/releases";
    static final int MAX_ENVIRONMENTS = 200;
    private static final long MAX_VALUES_BYTES = 2 * 1024 * 1024;
    private static final Pattern KEY = Pattern.compile("^(namespace|clusterURL):\\s*[\"']?([^\"'#\\s]+)[\"']?\\s*(?:#.*)?$");

    private ReleaseScanner() {
    }

    public static List<DeployEnvironment> scan(Path repository) {
        Path releases = repository.resolve(RELEASES);
        if (!Files.isDirectory(releases)) {
            return List.of();
        }
        List<DeployEnvironment> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(releases, 4)) {
            for (Path file : files.filter(path -> path.getFileName().toString().equals("values.yaml"))
                    .sorted(Comparator.naturalOrder()).toList()) {
                Path relative = releases.relativize(file);
                if (relative.getNameCount() != 4 || found.size() >= MAX_ENVIRONMENTS) {
                    continue;
                }
                String namespace = null;
                String clusterUrl = null;
                if (Files.size(file) <= MAX_VALUES_BYTES) {
                    for (String line : Files.readAllLines(file)) {
                        Matcher key = KEY.matcher(line);
                        if (key.matches()) {
                            if (key.group(1).equals("namespace")) {
                                namespace = key.group(2);
                            } else {
                                clusterUrl = key.group(2);
                            }
                        }
                    }
                }
                found.add(new DeployEnvironment(relative.getName(0).toString(), relative.getName(1).toString(),
                        relative.getName(2).toString(), namespace, clusterUrl,
                        RELEASES + "/" + relative.toString().replace('\\', '/'), null));
            }
        } catch (IOException e) {
            return found;
        }
        return found;
    }
}
