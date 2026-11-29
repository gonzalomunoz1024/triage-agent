package com.triage.agent.workspace.application;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.triage.agent.workspace.domain.TextEdit;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads and changes text files in the workspace folder on behalf of an agent. Nothing outside that
 * folder is touched, whatever path is asked for, and git's own files inside a repository are left
 * alone. Every problem is an IllegalArgumentException whose message tells the model what to do.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkspaceFiles {

    /** A change to one file. */
    public record Change(String path, TextEdit edit) {
    }

    static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
    static final int MAX_WRITE_CHARS = 1_000_000;
    static final int MAX_READ_LINES = 1500;
    static final int MAX_READ_CHARS = 80_000;
    static final int MAX_LINE_CHARS = 2000;
    /** How much of a change is shown back, to the model and to the person. */
    static final int MAX_DIFF_LINES = 80;

    private final WorkspaceInboundPort workspace;

    /**
     * The file with its line numbers.
     *
     * @param from the first line wanted, counted from 1; null for the start
     * @param to   the last line wanted; null for as far as fits
     */
    public String read(String path, Integer from, Integer to) {
        Path file = resolve(path, "read_file");
        if (Files.isDirectory(file)) {
            throw new IllegalArgumentException(shown(file) + " is a folder. List it with triage_run_command, for "
                    + "example: ls " + shown(file));
        }
        List<String> lines = text(file).lines().toList();
        int first = Math.max(1, from == null ? 1 : from);
        if (first > Math.max(1, lines.size())) {
            throw new IllegalArgumentException(shown(file) + " has " + lines.size() + " lines; line " + first
                    + " is past its end.");
        }
        int last = Math.min(lines.size(), to == null ? first + MAX_READ_LINES - 1 : Math.max(first, to));
        last = Math.min(last, first + MAX_READ_LINES - 1);
        StringBuilder body = new StringBuilder();
        int shownTo = first - 1;
        for (int number = first; number <= last; number++) {
            String line = lines.get(number - 1);
            if (line.length() > MAX_LINE_CHARS) {
                line = line.substring(0, MAX_LINE_CHARS) + " … [line cut]";
            }
            if (body.length() + line.length() > MAX_READ_CHARS && number > first) {
                break;
            }
            body.append(String.format("%6d\t", number)).append(line).append('\n');
            shownTo = number;
        }
        String head = lines.isEmpty() ? shown(file) + " is empty."
                : shown(file) + ", lines " + first + "-" + shownTo + " of " + lines.size()
                        + (shownTo < lines.size() && (to == null || shownTo < to)
                                ? " (ask for start_line " + (shownTo + 1) + " to read on)" : "");
        return head + "\n" + body;
    }

    /**
     * Makes every change, or none: each one is tried on the text first, and a file is written only
     * when all of its changes, and those of every other file named, fit.
     *
     * @return what changed, with the lines taken out and put in
     */
    public String edit(List<Change> changes) {
        if (changes == null || changes.isEmpty()) {
            throw new IllegalArgumentException("Nothing to change. Pass path, old_string and new_string.");
        }
        Map<Path, String> texts = new LinkedHashMap<>();
        Map<Path, List<TextEdit.Applied>> applied = new LinkedHashMap<>();
        for (Change change : changes) {
            Path file = resolve(change.path(), "edit_file");
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException(missing(file) + " Use write_file to create a file.");
            }
            String before = texts.containsKey(file) ? texts.get(file) : text(file);
            TextEdit.Applied result = change.edit().applyTo(before, shown(file));
            texts.put(file, result.text());
            applied.computeIfAbsent(file, ignored -> new ArrayList<>()).add(result);
        }
        StringBuilder report = new StringBuilder();
        int budget = MAX_DIFF_LINES;
        for (Map.Entry<Path, String> entry : texts.entrySet()) {
            Path file = entry.getKey();
            write(file, entry.getValue());
            List<TextEdit.Applied> results = applied.get(file);
            int places = results.stream().mapToInt(TextEdit.Applied::replacements).sum();
            log.info("file edited path={} places={}", file, places);
            report.append("Edited ").append(shown(file)).append(": ").append(places)
                    .append(places == 1 ? " place changed" : " places changed").append('\n');
            for (TextEdit.Applied result : results) {
                report.append("@@ line ").append(result.line())
                        .append(result.replacements() > 1 ? " and " + (result.replacements() - 1) + " more" : "").append('\n');
                budget = diff(report, "- ", result.before(), budget);
                budget = diff(report, "+ ", result.after(), budget);
            }
        }
        if (budget <= 0) {
            report.append("… the rest of the change is not shown\n");
        }
        return report.toString().stripTrailing();
    }

    /** Writes the whole file, creating it and its folders when they are not there. */
    public String write(String path, String content) {
        Path file = resolve(path, "write_file");
        if (content == null) {
            throw new IllegalArgumentException("content is missing. Pass the whole text of the file.");
        }
        if (content.length() > MAX_WRITE_CHARS) {
            throw new IllegalArgumentException("That is " + content.length() + " characters; write_file takes at most "
                    + MAX_WRITE_CHARS + ". Write a file this large with a command instead.");
        }
        if (Files.isDirectory(file)) {
            throw new IllegalArgumentException(shown(file) + " is a folder, not a file.");
        }
        boolean existed = Files.isRegularFile(file);
        long linesBefore = existed ? text(file).lines().count() : 0;
        try {
            Files.createDirectories(file.getParent());
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not create the folder for " + shown(file) + ": " + e.getMessage());
        }
        write(file, content);
        long lines = content.lines().count();
        log.info("file written path={} lines={} existed={}", file, lines, existed);
        return existed
                ? "Replaced " + shown(file) + ": it had " + linesBefore + " lines and now has " + lines + "."
                : "Created " + shown(file) + " with " + lines + (lines == 1 ? " line." : " lines.");
    }

    /** Whether a path names a place these tools may write to. Used to tell if there is anything to approve. */
    public boolean writable(String path) {
        try {
            resolve(path, "edit_file");
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The workspace folder, for the tools' descriptions. */
    public String folder() {
        return workspace.directory().toString();
    }

    // ── paths ────────────────────────────────────────────────────────────────

    /**
     * The file a path names, which is always inside the workspace folder: a path that leaves it,
     * by {@code ..}, by being absolute, or through a link, is refused.
     */
    Path resolve(String given, String tool) {
        if (given == null || given.isBlank()) {
            throw new IllegalArgumentException("path is missing. Pass the file's path, absolute or relative to the "
                    + "workspace folder.");
        }
        Path root;
        try {
            Path directory = workspace.directory();
            Files.createDirectories(directory);
            root = directory.toRealPath();
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException("The workspace folder is not available: " + e.getMessage());
        }
        String cleaned = given.strip();
        if (cleaned.equals("~") || cleaned.startsWith("~/")) {
            cleaned = System.getProperty("user.home", "") + cleaned.substring(1);
        }
        Path asked;
        try {
            asked = Path.of(cleaned);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("\"" + given + "\" is not a path.");
        }
        Path file = (asked.isAbsolute() ? asked : root.resolve(asked)).normalize();
        // what exists of the path is followed through its links before it is compared
        Path existing = file;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        Path real;
        try {
            real = existing == null ? file : existing.toRealPath().resolve(existing.relativize(file)).normalize();
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not look at " + given + ": " + e.getMessage());
        }
        if (!real.startsWith(root) || real.equals(root)) {
            throw new IllegalArgumentException(tool + " only works on files inside the workspace folder, " + root
                    + ". " + given + " is not in it. For a file elsewhere, use triage_run_command.");
        }
        for (Path part : root.relativize(real)) {
            if (part.toString().equals(".git")) {
                throw new IllegalArgumentException(tool + " leaves git's own files alone. Use a git command instead.");
            }
        }
        return real;
    }

    /** The path as a model would write it back: relative to the workspace folder. */
    private String shown(Path file) {
        try {
            return workspace.directory().toRealPath().relativize(file).toString();
        } catch (IOException | RuntimeException e) {
            return file.toString();
        }
    }

    /**
     * Says that a file is not there, and where it is when the path only lacks the folder of its
     * repository, which is the usual slip: paths start at the workspace folder, not in a repository.
     */
    private String missing(Path file) {
        String name = shown(file);
        try {
            Path root = workspace.directory().toRealPath();
            Path relative = root.relativize(file);
            try (Stream<Path> folders = Files.list(root)) {
                List<String> found = folders.filter(Files::isDirectory).map(folder -> folder.resolve(relative))
                        .filter(Files::isRegularFile).map(this::shown).sorted().limit(3).toList();
                if (!found.isEmpty()) {
                    return name + " does not exist. Paths start at the workspace folder: did you mean "
                            + String.join(" or ", found) + "?";
                }
            }
        } catch (IOException | RuntimeException e) {
            // no hint then
        }
        return name + " does not exist.";
    }

    // ── reading and writing ──────────────────────────────────────────────────

    private String text(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                throw new IllegalArgumentException(missing(file));
            }
            long size = Files.size(file);
            if (size > MAX_FILE_BYTES) {
                throw new IllegalArgumentException(shown(file) + " is " + size / (1024 * 1024) + " MB, which is too "
                        + "large for this tool. Look at a part of it with a command such as grep or sed.");
            }
            byte[] bytes = Files.readAllBytes(file);
            if (WorkspaceUploads.kindOf(bytes) != null) {
                throw new IllegalArgumentException(shown(file) + " is a picture, and this tool reads text. A picture "
                        + "the person attached is shown to you with the message it came with, when your model takes "
                        + "pictures. If you cannot see it, say so and ask the person what it shows.");
            }
            for (byte value : bytes) {
                if (value == 0) {
                    throw new IllegalArgumentException(shown(file) + " is not a text file.");
                }
            }
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException(shown(file) + " is not a text file in UTF-8.");
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not read " + shown(file) + ": " + e.getMessage());
        }
    }

    private void write(Path file, String text) {
        try {
            // written in place, so the file keeps its permissions
            Files.writeString(file, text, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not write " + shown(file) + ": " + e.getMessage());
        }
    }

    private static int diff(StringBuilder report, String mark, String text, int budget) {
        if (text.isEmpty()) {
            return budget;
        }
        for (String line : text.split("\n", -1)) {
            if (budget <= 0) {
                return budget;
            }
            String shownLine = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            report.append(mark).append(shownLine.length() > 300 ? shownLine.substring(0, 300) + " …" : shownLine).append('\n');
            budget--;
        }
        return budget;
    }
}
