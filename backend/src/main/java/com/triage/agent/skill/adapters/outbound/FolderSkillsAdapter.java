package com.triage.agent.skill.adapters.outbound;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.triage.agent.skill.domain.Skill;
import com.triage.agent.skill.ports.outbound.SkillSourcePort;

import lombok.extern.slf4j.Slf4j;

/**
 * Skills kept as files on this machine, in two kinds of place:
 * <ul>
 * <li>every repository in the workspace that has a {@code skills} or {@code .triage/skills}
 * folder, which is how a team shares skills: put them in a repository and add it;</li>
 * <li>the person's own folder, {@code ~/.triage-agent/skills} unless {@code TRIAGE_SKILLS_DIR}
 * names another. A file here replaces a built-in skill with the same file name.</li>
 * </ul>
 * A skill is {@code <name>.md}, or a folder {@code <name>} holding a {@code SKILL.md}.
 */
@Slf4j
@Component
@Order(2)
public class FolderSkillsAdapter implements SkillSourcePort {

    static final String FOLDER_SKILL = "SKILL.md";
    /** A file larger than this is not a skill anyone wrote by hand. */
    static final long MAX_FILE_BYTES = 200_000;
    static final int MAX_FILES_PER_FOLDER = 200;
    private static final List<String> REPO_FOLDERS = List.of("skills", ".triage/skills");

    private final Path own;
    private final Path workspace;

    public FolderSkillsAdapter(@Value("${triage.skills.dir:}") String skillsDir,
            @Value("${triage.home:${user.home}/.triage-agent}") String home,
            @Value("${triage.workspace.dir:${user.home}/triage-workspace}") String workspace) {
        this.own = skillsDir == null || skillsDir.isBlank() ? Path.of(home, "skills") : Path.of(skillsDir.strip());
        this.workspace = Path.of(workspace);
    }

    /** Where the person's own skills go; the page shows it. */
    public Path ownFolder() {
        return own;
    }

    @Override
    public List<Skill> load() {
        List<Skill> skills = new ArrayList<>();
        for (Path repo : children(workspace)) {
            if (!Files.isDirectory(repo) || repo.getFileName().toString().startsWith(".")) {
                continue;
            }
            String name = repo.getFileName().toString();
            for (String folder : REPO_FOLDERS) {
                skills.addAll(read(repo.resolve(folder), name + "/", name));
            }
        }
        // last, so the person's own file wins over a built-in one with the same name
        skills.addAll(read(own, "", Skill.YOURS));
        return skills;
    }

    private static List<Skill> read(Path folder, String idPrefix, String source) {
        List<Skill> skills = new ArrayList<>();
        if (!Files.isDirectory(folder)) {
            return skills;
        }
        for (Path entry : children(folder)) {
            String name = entry.getFileName().toString();
            Path file;
            String id;
            if (Files.isRegularFile(entry) && name.toLowerCase().endsWith(".md") && name.length() > 3
                    && !name.equalsIgnoreCase("README.md")) {
                file = entry;
                id = name.substring(0, name.length() - 3);
            } else if (Files.isDirectory(entry) && Files.isRegularFile(entry.resolve(FOLDER_SKILL))) {
                file = entry.resolve(FOLDER_SKILL);
                id = name;
            } else {
                continue;
            }
            try {
                if (Files.size(file) > MAX_FILE_BYTES) {
                    continue;
                }
                skills.add(Skill.parse(idPrefix + id, source, Files.readString(file, StandardCharsets.UTF_8)));
            } catch (IOException | RuntimeException e) {
                // not text, or gone since the folder was listed: not a skill
                log.debug("skipping {}: {}", file, e.toString());
            }
        }
        return skills;
    }

    /** The entries of a folder by name, or none when it cannot be listed. */
    private static List<Path> children(Path folder) {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(folder)) {
            return entries.sorted().limit(MAX_FILES_PER_FOLDER).toList();
        } catch (IOException e) {
            return List.of();
        }
    }
}
