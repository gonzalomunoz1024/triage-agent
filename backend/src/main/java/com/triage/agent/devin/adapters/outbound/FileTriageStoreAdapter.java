package com.triage.agent.devin.adapters.outbound;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.ports.outbound.TriageStorePort;

import lombok.extern.slf4j.Slf4j;

/**
 * Keeps triages on this Mac under {@code ~/.triage-agent/devin/}: one folder per triage with
 * {@code triage.json} and the evidence files, readable only by the user. Writes go to a temporary
 * file first and are then moved into place, so a crash never leaves half a file. (Mongo comes later
 * with Projects; this keeps the Devin slice independent of it.)
 */
@Slf4j
@Component
public class FileTriageStoreAdapter implements TriageStorePort {

    static final String TRIAGE_FILE = "triage.json";
    static final String PLAYBOOKS_FILE = "generated-playbooks.json";

    private final Path root;
    private final ObjectMapper mapper;

    public FileTriageStoreAdapter(@Value("${triage.home:${user.home}/.triage-agent}") String home, ObjectMapper mapper) {
        this.root = Path.of(home, "devin");
        this.mapper = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT)
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        try {
            Files.createDirectories(root.resolve("triages"));
            restrict(root, "rwx------");
            restrict(root.resolve("triages"), "rwx------");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized void save(DevinTriage triage) {
        try {
            write(folder(triage.id()).resolve(TRIAGE_FILE), mapper.writeValueAsBytes(triage));
        } catch (IOException e) {
            log.warn("could not save triage {}: {}", triage.id(), e.toString());
        }
    }

    @Override
    public List<DevinTriage> loadAll() {
        List<DevinTriage> all = new ArrayList<>();
        try (Stream<Path> folders = Files.list(root.resolve("triages"))) {
            folders.map(folder -> folder.resolve(TRIAGE_FILE)).filter(Files::isRegularFile).forEach(file -> {
                try {
                    all.add(mapper.readValue(file.toFile(), DevinTriage.class));
                } catch (IOException e) {
                    log.warn("skipping unreadable triage {}: {}", file, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("could not list triages: {}", e.toString());
        }
        return all;
    }

    @Override
    public Path folder(String triageId) {
        if (triageId == null || !triageId.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("Not a triage id: " + triageId);
        }
        Path folder = root.resolve("triages").resolve(triageId);
        try {
            if (!Files.isDirectory(folder)) {
                Files.createDirectories(folder);
                restrict(folder, "rwx------");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return folder;
    }

    @Override
    public synchronized Map<String, String> playbookIds() {
        Path file = root.resolve(PLAYBOOKS_FILE);
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        try {
            return mapper.readValue(file.toFile(), new TypeReference<LinkedHashMap<String, String>>() {
            });
        } catch (IOException e) {
            log.warn("could not read {}: {}", file, e.getMessage());
            return Map.of();
        }
    }

    @Override
    public synchronized void rememberPlaybook(String key, String playbookId) {
        Map<String, String> next = new LinkedHashMap<>(playbookIds());
        next.put(key, playbookId);
        writePlaybooks(next);
    }

    @Override
    public synchronized void forgetPlaybook(String key) {
        Map<String, String> next = new LinkedHashMap<>(playbookIds());
        if (next.remove(key) != null) {
            writePlaybooks(next);
        }
    }

    private void writePlaybooks(Map<String, String> ids) {
        try {
            write(root.resolve(PLAYBOOKS_FILE), mapper.writeValueAsBytes(ids));
        } catch (IOException e) {
            log.warn("could not save generated playbook ids: {}", e.toString());
        }
    }

    private static void write(Path file, byte[] bytes) throws IOException {
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temp, bytes);
        restrict(temp, "rw-------");
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void restrict(Path path, String permissions) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        } catch (UnsupportedOperationException | IOException e) {
            // not a POSIX file system
        }
    }
}
