package com.triage.agent.bridge.adapters.outbound;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.bridge.domain.SavedSession;
import com.triage.agent.bridge.domain.SessionSummary;
import com.triage.agent.bridge.ports.outbound.SessionStorePort;

import lombok.extern.slf4j.Slf4j;

/**
 * Keeps each session as one JSON file, {@code <home>/sessions/<id>.json}, that only the current
 * user can read. A session holds what the person typed and what commands printed, so it stays on
 * this machine and nowhere else.
 */
@Slf4j
@Component
public class FileSessionStoreAdapter implements SessionStorePort {

    static final String FOLDER = "sessions";
    static final String SUFFIX = ".json";
    /** Ids are made by the app. Anything else is not a file of ours, and never a path. */
    private static final Pattern ID = Pattern.compile("[0-9a-fA-F-]{8,64}");
    /** A file this large is not read: it is not something this app wrote. */
    static final long MAX_FILE_BYTES = 200L * 1024 * 1024;

    private final Path folder;
    private final boolean enabled;
    private final ObjectMapper mapper;
    /** The summary of each file as it was last read, so the list does not open every file every time. */
    private final Map<String, Listed> listed = new ConcurrentHashMap<>();

    private record Listed(long modified, long size, SessionSummary summary) {
    }

    public FileSessionStoreAdapter(@Value("${triage.home:${user.home}/.triage-agent}") String home,
            @Value("${triage.sessions.save:true}") boolean enabled, ObjectMapper mapper) {
        this.folder = Path.of(home).resolve(FOLDER);
        this.enabled = enabled;
        this.mapper = mapper;
    }

    @Override
    public String place() {
        return enabled ? folder.toString() : null;
    }

    @Override
    public void save(SavedSession session) {
        if (!enabled) {
            return;
        }
        Path file = file(session.summary().id()).orElseThrow(
                () -> new IllegalArgumentException("Not a session id: " + session.summary().id()));
        try {
            Files.createDirectories(folder);
            restrict(folder, "rwx------");
            Path partial = folder.resolve(file.getFileName() + ".part");
            mapper.writeValue(partial.toFile(), session);
            restrict(partial, "rw-------");
            // a reader sees the old file or the new one, never half of either
            try {
                Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException notAtomic) {
                Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save the session to " + file, e);
        }
    }

    @Override
    public Optional<SavedSession> load(String id) {
        Optional<Path> file = enabled ? file(id) : Optional.empty();
        if (file.isEmpty() || !Files.isRegularFile(file.get())) {
            return Optional.empty();
        }
        try {
            if (Files.size(file.get()) > MAX_FILE_BYTES) {
                log.warn("session file {} is too large to read", file.get());
                return Optional.empty();
            }
            SavedSession session = mapper.readValue(file.get().toFile(), SavedSession.class);
            return session.summary() == null || !id.equals(session.summary().id()) ? Optional.empty() : Optional.of(session);
        } catch (IOException | RuntimeException e) {
            log.warn("session file {} could not be read: {}", file.get(), e.toString());
            return Optional.empty();
        }
    }

    @Override
    public List<SessionSummary> list() {
        if (!enabled || !Files.isDirectory(folder)) {
            return List.of();
        }
        List<SessionSummary> summaries = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*" + SUFFIX)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                String id = name.substring(0, name.length() - SUFFIX.length());
                if (!ID.matcher(id).matches()) {
                    continue;
                }
                summary(id, file).ifPresent(summary -> {
                    summaries.add(summary);
                    seen.add(id);
                });
            }
        } catch (IOException e) {
            log.warn("the sessions folder {} could not be listed: {}", folder, e.toString());
        }
        listed.keySet().retainAll(seen);
        return summaries;
    }

    /** Reads the start of the file only: the summary is the first thing in it. */
    private Optional<SessionSummary> summary(String id, Path file) {
        try {
            long modified = Files.getLastModifiedTime(file).toMillis();
            long size = Files.size(file);
            Listed known = listed.get(id);
            if (known != null && known.modified() == modified && known.size() == size) {
                return Optional.of(known.summary());
            }
            SessionSummary summary = null;
            try (InputStream in = Files.newInputStream(file); JsonParser parser = mapper.getFactory().createParser(in)) {
                if (parser.nextToken() == JsonToken.START_OBJECT) {
                    while (parser.nextToken() == JsonToken.FIELD_NAME) {
                        String field = parser.currentName();
                        parser.nextToken();
                        if (field.equals("summary")) {
                            summary = mapper.readValue(parser, SessionSummary.class);
                            break;
                        }
                        if (field.equals("transcript") || field.equals("turns")) {
                            // the long parts came first: not a file in the layout this app writes
                            break;
                        }
                        parser.skipChildren();
                    }
                }
            }
            if (summary == null || !id.equals(summary.id())) {
                return Optional.empty();
            }
            listed.put(id, new Listed(modified, size, summary));
            return Optional.of(summary);
        } catch (NoSuchFileException gone) {
            return Optional.empty();
        } catch (IOException | RuntimeException e) {
            log.warn("session file {} could not be read: {}", file, e.toString());
            return Optional.empty();
        }
    }

    @Override
    public boolean delete(String id) {
        Optional<Path> file = enabled ? file(id) : Optional.empty();
        if (file.isEmpty()) {
            return false;
        }
        listed.remove(id);
        try {
            return Files.deleteIfExists(file.get());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the session file " + file.get(), e);
        }
    }

    private Optional<Path> file(String id) {
        return id != null && ID.matcher(id).matches() ? Optional.of(folder.resolve(id + SUFFIX)) : Optional.empty();
    }

    private static void restrict(Path path, String permissions) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions));
        } catch (UnsupportedOperationException | IOException e) {
            // not a POSIX file system: the folder is under the user's home, which is the best there is
        }
    }
}
