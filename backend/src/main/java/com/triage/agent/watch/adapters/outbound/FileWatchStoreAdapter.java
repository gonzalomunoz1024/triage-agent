package com.triage.agent.watch.adapters.outbound;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.watch.ports.outbound.WatchStorePort;

import lombok.extern.slf4j.Slf4j;

/**
 * Keeps the watches and their signals in one JSON file, {@code <home>/watches.json}, that only the
 * current user can read. A signal holds a few lines a pod logged, so the file stays on this machine.
 */
@Slf4j
@Component
public class FileWatchStoreAdapter implements WatchStorePort {

    static final String FILE = "watches.json";
    /** A file this large is not read: it is not something this app wrote. */
    static final long MAX_FILE_BYTES = 20L * 1024 * 1024;

    private final Path folder;
    private final ObjectMapper mapper;

    public FileWatchStoreAdapter(@Value("${triage.home:${user.home}/.triage-agent}") String home, ObjectMapper mapper) {
        this.folder = Path.of(home);
        this.mapper = mapper;
    }

    @Override
    public Kept load() {
        Path file = folder.resolve(FILE);
        if (!Files.isRegularFile(file)) {
            return Kept.NOTHING;
        }
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                log.warn("the watches file {} is too large to read", file);
                return Kept.NOTHING;
            }
            Kept kept = mapper.readValue(file.toFile(), Kept.class);
            return kept == null ? Kept.NOTHING : kept;
        } catch (IOException | RuntimeException e) {
            log.warn("the watches file {} could not be read: {}", file, e.toString());
            return Kept.NOTHING;
        }
    }

    @Override
    public synchronized void save(Kept kept) {
        Path file = folder.resolve(FILE);
        try {
            Files.createDirectories(folder);
            Path partial = folder.resolve(FILE + ".part");
            mapper.writeValue(partial.toFile(), kept);
            restrict(partial);
            // a reader sees the old file or the new one, never half of either
            try {
                Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException notAtomic) {
                Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save the watches to " + file, e);
        }
    }

    private static void restrict(Path path) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException e) {
            // not a POSIX file system: the folder is under the user's home, which is the best there is
        }
    }
}
