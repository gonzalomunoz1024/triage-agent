package com.triage.agent.workspace.adapters.inbound;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.bridge.domain.VsCodeToolPolicy;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;
import com.triage.agent.workspace.application.WorkspaceFiles;
import com.triage.agent.workspace.domain.TextEdit;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Offers the files of the workspace folder to agents as three tools: {@code read_file},
 * {@code edit_file} and {@code write_file}. The app runs them itself, so they work the same for
 * every agent and need nothing from VS Code, whose own file tools only work inside its chat view.
 * Reading runs straight away. A change waits for the person's approval, which auto-run gives.
 */
@Component
@Order(3)
@RequiredArgsConstructor
public class FileToolbeltAdapter implements ToolbeltPort {

    public static final String ID = "files";
    public static final String READ_FILE = "read_file";
    public static final String EDIT_FILE = "edit_file";
    public static final String WRITE_FILE = "write_file";

    private static final Map<String, Object> PATH = Map.of("type", "string", "description",
            "The file: absolute, or relative to the workspace folder, for example checkout/src/main/App.java.");
    private static final Map<String, Object> OLD = Map.of("type", "string", "description",
            "The exact text to replace, copied from the file with its indentation and without line numbers. "
                    + "It must be in the file exactly once unless replace_all is true: add the lines around it "
                    + "when it is not.");
    private static final Map<String, Object> NEW = Map.of("type", "string", "description",
            "The text that takes its place. Empty removes old_string.");
    private static final Map<String, Object> ALL = Map.of("type", "boolean", "description",
            "true to replace every occurrence of old_string.");

    private static final ToolDefinition READ = new ToolDefinition(
            READ_FILE,
            "Reads a text file in the workspace folder and returns it with line numbers, so that you can name the "
                    + "file and line you mean. Up to 1500 lines come back at once; pass start_line and end_line "
                    + "for a part of a longer file.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "path", PATH,
                            "start_line", Map.of("type", "integer", "description", "The first line wanted, from 1."),
                            "end_line", Map.of("type", "integer", "description", "The last line wanted.")),
                    "required", List.of("path")));

    private static final ToolDefinition EDIT = new ToolDefinition(
            EDIT_FILE,
            "Changes a text file in the workspace folder by replacing an exact piece of its text. Read the file "
                    + "first. For one change pass old_string and new_string; for several changes to the same file "
                    + "pass edits, which are made in order and all together or not at all. Returns the lines that "
                    + "were taken out and put in.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "path", PATH,
                            "old_string", OLD,
                            "new_string", NEW,
                            "replace_all", ALL,
                            "edits", Map.of(
                                    "type", "array",
                                    "description", "Several changes instead of one old_string and new_string.",
                                    "items", Map.of(
                                            "type", "object",
                                            "properties", Map.of("old_string", OLD, "new_string", NEW, "replace_all", ALL),
                                            "required", List.of("old_string", "new_string")))),
                    "required", List.of("path")));

    private static final ToolDefinition WRITE = new ToolDefinition(
            WRITE_FILE,
            "Writes a whole text file in the workspace folder: it creates the file, and the folders it needs, or "
                    + "replaces what the file held. To change part of a file that exists, use edit_file instead.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "path", PATH,
                            "content", Map.of("type", "string", "description", "The whole text of the file.")),
                    "required", List.of("path", "content")));

    private final WorkspaceFiles files;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String label() {
        return "Files in the workspace";
    }

    @Override
    public String description() {
        return "The model can read the files in your workspace folder and change them. A change waits for your "
                + "approval, unless auto-run is on.";
    }

    @Override
    public List<ToolDefinition> tools() {
        return List.of(READ, EDIT, WRITE);
    }

    @Override
    public int maxToolRounds() {
        return 30;
    }

    @Override
    public Mono<String> instructions() {
        return Mono.fromCallable(() -> """
                To read and change files in the workspace folder, %s, use read_file, edit_file and write_file. \
                They work on files in that folder only.
                - read_file shows a file with line numbers. When you point at code, name the file and the line.
                - edit_file replaces an exact piece of text: read the file first and copy old_string from it, \
                without the line numbers. write_file writes a whole file.
                - Change files only when the user asked for a change. When they asked what is wrong, say what \
                you would change and where, and leave the files as they are.
                - VS Code's own tools for editing files do not work from here. Use these instead.""".formatted(files.folder()))
                .onErrorReturn("");
    }

    @Override
    public ToolRisk risk(String name, Map<String, Object> input) {
        boolean reads = READ_FILE.equals(name);
        List<String> paths = EDIT_FILE.equals(name)
                ? changes(input).stream().map(WorkspaceFiles.Change::path).filter(Objects::nonNull).toList()
                : Stream.ofNullable(text(input, PATH_KEYS)).toList();
        // the same rule a shell command is held to: cat .env always waits for the person, so does this
        if (paths.stream().anyMatch(VsCodeToolPolicy::credentialFile)) {
            return ToolRisk.alwaysAsk("It " + (reads ? "reads" : "changes") + " a file that may hold credentials");
        }
        if (reads) {
            return ToolRisk.none();
        }
        // a path these tools refuse is explained by the call itself: there is nothing to approve
        boolean writable = !paths.isEmpty() && paths.stream().allMatch(files::writable);
        return writable ? ToolRisk.ask("It changes a file in your workspace folder") : ToolRisk.none();
    }

    @Override
    public Mono<ToolOutput> call(String name, Map<String, Object> input) {
        return Mono.fromCallable(() -> ToolOutput.ok(run(name, input)))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(IllegalArgumentException.class, error -> Mono.just(ToolOutput.failed(error.getMessage())));
    }

    private String run(String name, Map<String, Object> input) {
        return switch (name) {
            case READ_FILE -> files.read(text(input, PATH_KEYS), number(input, "start_line", "startLine", "offset", "from"),
                    number(input, "end_line", "endLine", "to"));
            case EDIT_FILE -> files.edit(changes(input));
            case WRITE_FILE -> files.write(text(input, PATH_KEYS), text(input, List.of("content", "contents", "text")));
            // not a problem of the model's: let it surface as an error
            default -> throw new IllegalStateException("Unknown tool: " + name);
        };
    }

    // ── reading what a model sent ────────────────────────────────────────────

    // models do not always follow the schema, and Copilot's own edit tools name these differently
    private static final List<String> PATH_KEYS = List.of("path", "file_path", "filePath", "file", "filename");
    private static final List<String> OLD_KEYS = List.of("old_string", "oldString", "old_str", "old_text", "old");
    private static final List<String> NEW_KEYS = List.of("new_string", "newString", "new_str", "new_text", "new");
    private static final List<String> ALL_KEYS = List.of("replace_all", "replaceAll");
    private static final List<String> LIST_KEYS = List.of("edits", "replacements", "changes");

    /** One change from the top of the input, or one per entry of its list; an entry may name a file of its own. */
    static List<WorkspaceFiles.Change> changes(Map<String, Object> input) {
        List<WorkspaceFiles.Change> changes = new ArrayList<>();
        if (input == null) {
            return changes;
        }
        String path = text(input, PATH_KEYS);
        if (present(input, OLD_KEYS) || present(input, NEW_KEYS)) {
            changes.add(new WorkspaceFiles.Change(path, edit(input)));
        }
        for (String key : LIST_KEYS) {
            if (input.get(key) instanceof Collection<?> list) {
                for (Object entry : list) {
                    if (entry instanceof Map<?, ?> raw) {
                        Map<String, Object> fields = new java.util.LinkedHashMap<>();
                        raw.forEach((field, value) -> fields.put(String.valueOf(field), value));
                        String own = text(fields, PATH_KEYS);
                        changes.add(new WorkspaceFiles.Change(own == null ? path : own, edit(fields)));
                    }
                }
            }
        }
        return changes;
    }

    private static TextEdit edit(Map<String, Object> fields) {
        Object all = fields.get(ALL_KEYS.stream().filter(fields::containsKey).findFirst().orElse(ALL_KEYS.get(0)));
        return new TextEdit(text(fields, OLD_KEYS), text(fields, NEW_KEYS),
                Boolean.TRUE.equals(all) || "true".equalsIgnoreCase(String.valueOf(all)));
    }

    private static boolean present(Map<String, Object> input, List<String> keys) {
        return keys.stream().anyMatch(key -> input.get(key) != null);
    }

    private static String text(Map<String, Object> input, List<String> keys) {
        if (input == null) {
            return null;
        }
        for (String key : keys) {
            Object value = input.get(key);
            if (value != null) {
                return String.valueOf(value);
            }
        }
        return null;
    }

    private static Integer number(Map<String, Object> input, String... keys) {
        if (input == null) {
            return null;
        }
        for (String key : keys) {
            Object value = input.get(key);
            if (value instanceof Number number) {
                return number.intValue();
            }
            if (value instanceof String string) {
                try {
                    return Integer.parseInt(string.strip());
                } catch (NumberFormatException e) {
                    // not a number: as if it was left out
                }
            }
        }
        return null;
    }
}
