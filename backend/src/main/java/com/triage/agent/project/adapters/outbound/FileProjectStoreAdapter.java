package com.triage.agent.project.adapters.outbound;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.triage.agent.project.domain.Project;
import com.triage.agent.project.ports.outbound.ProjectStorePort;

import lombok.extern.slf4j.Slf4j;

/**
 * Keeps each project as one JSON file, {@code <home>/projects/<id>.json}, that only the current user
 * can read. A project names repositories and cluster logins the person works with, so it stays on
 * this machine. Until projects move to MongoDB this is where they live.
 */
@Slf4j
@Component
public class FileProjectStoreAdapter implements ProjectStorePort {

    static final String FOLDER = "projects";
    static final String SUFFIX = ".json";
    /** Ids are made by the app. Anything else is not a file of ours, and never a path. */
    private static final Pattern ID = Pattern.compile("[0-9a-fA-F-]{8,64}");
    /** A file this large is not read: it is not something this app wrote. */
    static final long MAX_FILE_BYTES = 1024L * 1024;

    private final Path folder;
    private final ObjectMapper mapper;

    public FileProjectStoreAdapter(@Value("${triage.home:${user.home}/.triage-agent}") String home, ObjectMapper mapper) {
        this.folder = Path.of(home).resolve(FOLDER);
        this.mapper = mapper;
    }

    @Override
    public String place() {
        return folder.toString();
    }

    @Override
    public void save(Project project) {
        Path file = file(project.id()).orElseThrow(() -> new IllegalArgumentException("Not a project id: " + project.id()));
        try {
            Files.createDirectories(folder);
            restrict(folder, "rwx------");
            Path partial = folder.resolve(file.getFileName() + ".part");
            mapper.writeValue(partial.toFile(), project);
            restrict(partial, "rw-------");
            // a reader sees the old file or the new one, never half of either
            try {
                Files.move(partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException notAtomic) {
                Files.move(partial, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save the project to " + file, e);
        }
    }

    @Override
    public Optional<Project> load(String id) {
        return file(id).flatMap(file -> read(id, file));
    }

    @Override
    public List<Project> list() {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        List<Project> projects = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(folder, "*" + SUFFIX)) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                String id = name.substring(0, name.length() - SUFFIX.length());
                if (ID.matcher(id).matches()) {
                    read(id, file).ifPresent(projects::add);
                }
            }
        } catch (IOException e) {
            log.warn("the projects folder {} could not be listed: {}", folder, e.toString());
        }
        return projects;
    }

    @Override
    public boolean delete(String id) {
        Optional<Path> file = file(id);
        if (file.isEmpty()) {
            return false;
        }
        try {
            return Files.deleteIfExists(file.get());
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the project file " + file.get(), e);
        }
    }

    /** The project in the file, when the file is one this app wrote under that id. */
    private Optional<Project> read(String id, Path file) {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            if (Files.size(file) > MAX_FILE_BYTES) {
                log.warn("project file {} is too large to read", file);
                return Optional.empty();
            }
            Project project = mapper.readValue(file.toFile(), Project.class);
            if (project == null || !id.equals(project.id()) || project.name() == null) {
                log.warn("project file {} does not hold the project it is named after", file);
                return Optional.empty();
            }
            return Optional.of(project);
        } catch (IOException | RuntimeException e) {
            log.warn("project file {} could not be read: {}", file, e.toString());
            return Optional.empty();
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
