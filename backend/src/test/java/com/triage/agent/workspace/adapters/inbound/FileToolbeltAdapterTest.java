package com.triage.agent.workspace.adapters.inbound;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.workspace.application.WorkspaceFiles;
import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import reactor.core.publisher.Mono;

class FileToolbeltAdapterTest {

    @TempDir
    Path workspace;

    private Path banner;
    private FileToolbeltAdapter adapter;

    @BeforeEach
    void setUp() throws IOException {
        banner = workspace.resolve("checkout/src/Banner.tsx");
        Files.createDirectories(banner.getParent());
        Files.writeString(banner, "export const Banner = () => <div>Checkout</div>\n");
        adapter = new FileToolbeltAdapter(new WorkspaceFiles(new FolderOnly(workspace)));
    }

    @Test
    void offersThreeToolsAndTakesPartInAll() {
        assertThat(adapter.id()).isEqualTo("files");
        assertThat(adapter.tools()).extracting(ToolDefinition::name).containsExactly("read_file", "edit_file", "write_file");
        assertThat(adapter.inAll()).isTrue();
        assertThat(adapter.instructions().block()).contains(workspace.toString()).contains("name the file and the line")
                .contains("Change files only when the user asked for a change");
    }

    @Test
    void readingNeverAsksAndAChangeAsksInAWayAutoRunApproves() {
        assertThat(adapter.risk("read_file", Map.of("path", "checkout/src/Banner.tsx"))).isEqualTo(ToolRisk.none());
        assertThat(adapter.risk("edit_file", Map.of("path", "checkout/src/Banner.tsx", "old_string", "a", "new_string", "b")))
                .isEqualTo(ToolRisk.ask("It changes a file in your workspace folder"));
        assertThat(adapter.risk("write_file", Map.of("path", "checkout/src/New.tsx", "content", "x")))
                .isEqualTo(ToolRisk.ask("It changes a file in your workspace folder"));
    }

    @Test
    void aCallThatWillBeRefusedAnywayDoesNotAskFirst() {
        assertThat(adapter.risk("write_file", Map.of("path", "/etc/hosts", "content", "x"))).isEqualTo(ToolRisk.none());
        assertThat(adapter.risk("edit_file", Map.of("old_string", "a", "new_string", "b"))).isEqualTo(ToolRisk.none());
        assertThat(adapter.risk("write_file", Map.of())).isEqualTo(ToolRisk.none());

        ToolOutput output = adapter.call("write_file", Map.of("path", "/etc/hosts", "content", "x")).block();
        assertThat(output.outcome()).isEqualTo(ToolOutput.FAILED);
        assertThat(output.content()).contains("write_file only works on files inside the workspace folder");
    }

    @Test
    void aFileThatMayHoldCredentialsAlwaysWaitsForThePerson() {
        ToolRisk read = adapter.risk("read_file", Map.of("path", "checkout/.env"));
        assertThat(read.level()).isEqualTo(ToolRisk.ALWAYS_ASK);
        assertThat(read.reason()).isEqualTo("It reads a file that may hold credentials");

        ToolRisk edit = adapter.risk("edit_file",
                Map.of("edits", List.of(Map.of("path", "checkout/.env.local", "old_string", "a", "new_string", "b"))));
        assertThat(edit.level()).isEqualTo(ToolRisk.ALWAYS_ASK);
        assertThat(edit.reason()).isEqualTo("It changes a file that may hold credentials");
    }

    @Test
    void readsEditsAndWrites() throws IOException {
        ToolOutput read = adapter.call("read_file", Map.of("path", "checkout/src/Banner.tsx")).block();
        assertThat(read.outcome()).isEqualTo(ToolOutput.OK);
        assertThat(read.content()).startsWith("checkout/src/Banner.tsx, lines 1-1 of 1\n     1\texport const Banner");

        ToolOutput edit = adapter.call("edit_file",
                Map.of("path", "checkout/src/Banner.tsx", "old_string", "Checkout", "new_string", "Cart")).block();
        assertThat(edit.outcome()).isEqualTo(ToolOutput.OK);
        assertThat(edit.content()).isEqualTo("""
                Edited checkout/src/Banner.tsx: 1 place changed
                @@ line 1
                - export const Banner = () => <div>Checkout</div>
                + export const Banner = () => <div>Cart</div>""");
        assertThat(Files.readString(banner)).isEqualTo("export const Banner = () => <div>Cart</div>\n");

        ToolOutput write = adapter.call("write_file", Map.of("path", "checkout/NOTES.md", "content", "# Notes\n")).block();
        assertThat(write.content()).isEqualTo("Created checkout/NOTES.md with 1 line.");
    }

    @Test
    void aMistakeComesBackAsAFailedCallThatSaysWhatToDo() {
        ToolOutput output = adapter.call("edit_file",
                Map.of("path", "checkout/src/Banner.tsx", "old_string", "Basket", "new_string", "Cart")).block();

        assertThat(output.outcome()).isEqualTo(ToolOutput.FAILED);
        assertThat(output.content()).startsWith("old_string was not found in checkout/src/Banner.tsx.");
    }

    /** Models do not always keep to the schema, and Copilot's own edit tools name the same things differently. */
    @Test
    void understandsTheNamesOtherEditToolsUse() throws IOException {
        ToolOutput output = adapter.call("edit_file", Map.of(
                "explanation", "rename the banner",
                "replacements", List.of(
                        Map.of("filePath", banner.toString(), "oldString", "Checkout", "newString", "Cart"),
                        Map.of("filePath", banner.toString(), "oldString", "Banner", "newString", "Header", "replaceAll", true))))
                .block();

        assertThat(output.outcome()).as(output.content()).isEqualTo(ToolOutput.OK);
        assertThat(Files.readString(banner)).isEqualTo("export const Header = () => <div>Cart</div>\n");

        adapter.call("read_file", Map.of("filePath", banner.toString(), "startLine", "1", "endLine", 1)).block();
        assertThat(adapter.call("write_file", Map.of("file_path", "checkout/a.txt", "contents", "a\n")).block().outcome())
                .isEqualTo(ToolOutput.OK);
    }

    private record FolderOnly(Path directory) implements WorkspaceInboundPort {

        @Override
        public Mono<WorkspaceStatus> status() {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public RepoPlan plan(String reference) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Mono<RepoResult> use(String reference, String branch, boolean update) {
            return Mono.error(new UnsupportedOperationException());
        }

        @Override
        public Mono<RepoBranches> branches(String name, boolean refresh) {
            return Mono.error(new UnsupportedOperationException());
        }
    }
}
