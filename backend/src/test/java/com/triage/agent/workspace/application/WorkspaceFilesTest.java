package com.triage.agent.workspace.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.TextEdit;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import reactor.core.publisher.Mono;

class WorkspaceFilesTest {

    @TempDir
    Path temp;

    private Path workspace;
    private Path banner;
    private WorkspaceFiles files;

    @BeforeEach
    void setUp() throws IOException {
        workspace = Files.createDirectories(temp.resolve("triage-workspace"));
        banner = workspace.resolve("checkout/src/Banner.tsx");
        Files.createDirectories(banner.getParent());
        Files.writeString(banner, "export function Banner() {\n  return <div className=\"banner\">Checkout</div>\n}\n");
        files = new WorkspaceFiles(new FolderOnly(workspace));
    }

    private static WorkspaceFiles.Change change(String path, String oldText, String newText) {
        return new WorkspaceFiles.Change(path, new TextEdit(oldText, newText, false));
    }

    // ── reading ──────────────────────────────────────────────────────────────

    @Test
    void readsAFileWithItsLineNumbers() {
        assertThat(files.read("checkout/src/Banner.tsx", null, null)).isEqualTo("""
                checkout/src/Banner.tsx, lines 1-3 of 3
                     1\texport function Banner() {
                     2\t  return <div className="banner">Checkout</div>
                     3\t}
                """);
        // an absolute path inside the folder names the same file
        assertThat(files.read(banner.toString(), 2, 2)).isEqualTo("""
                checkout/src/Banner.tsx, lines 2-2 of 3
                     2\t  return <div className="banner">Checkout</div>
                """);
    }

    @Test
    void aLongFileComesBackInPartsAndSaysWhereToReadOn() throws IOException {
        StringBuilder text = new StringBuilder();
        for (int line = 1; line <= WorkspaceFiles.MAX_READ_LINES + 20; line++) {
            text.append("line ").append(line).append('\n');
        }
        Files.writeString(workspace.resolve("checkout/long.txt"), text);

        String first = files.read("checkout/long.txt", null, null);

        assertThat(first).startsWith("checkout/long.txt, lines 1-1500 of 1520 (ask for start_line 1501 to read on)\n")
                .endsWith("  1500\tline 1500\n");
        assertThat(files.read("checkout/long.txt", 1501, null)).startsWith("checkout/long.txt, lines 1501-1520 of 1520\n");
        assertThatThrownBy(() -> files.read("checkout/long.txt", 2000, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("line 2000 is past its end");
    }

    @Test
    void aPathThatOnlyLacksItsRepositoryIsPointedTheRightWay() {
        assertThatThrownBy(() -> files.read("src/Banner.tsx", null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("src/Banner.tsx does not exist. Paths start at the workspace folder: did you mean "
                        + "checkout/src/Banner.tsx?");
        assertThatThrownBy(() -> files.read("checkout/src/Nothing.tsx", null, null))
                .hasMessage("checkout/src/Nothing.tsx does not exist.");
        assertThatThrownBy(() -> files.read("checkout/src", null, null)).hasMessageContaining("is a folder");
    }

    @Test
    void refusesAFileThatIsNotText() throws IOException {
        Files.write(workspace.resolve("checkout/logo.png"), new byte[] { (byte) 0x89, 'P', 'N', 'G', 0, 1, 2 });

        assertThatThrownBy(() -> files.read("checkout/logo.png", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("checkout/logo.png is not a text file.");
    }

    @Test
    void aPictureIsNotReadAsTextAndTheModelIsToldWhereItSeesIt() throws IOException {
        Files.createDirectories(workspace.resolve("uploads"));
        Files.write(workspace.resolve("uploads/login-error.png"),
                new byte[] { (byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13 });

        assertThatThrownBy(() -> files.read("uploads/login-error.png", null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageStartingWith("uploads/login-error.png is a picture, and this tool reads text.")
                .hasMessageContaining("shown to you with the message it came with")
                .hasMessageContaining("If you cannot see it, say so");
    }

    // ── changing ─────────────────────────────────────────────────────────────

    @Test
    void anEditChangesTheFileAndShowsTheLinesTakenOutAndPutIn() throws IOException {
        String report = files.edit(List.of(change("checkout/src/Banner.tsx",
                "  return <div className=\"banner\">Checkout</div>",
                "  return (\n    <div className=\"banner\">\n      Checkout <small>v2</small>\n    </div>\n  )")));

        assertThat(report).isEqualTo("""
                Edited checkout/src/Banner.tsx: 1 place changed
                @@ line 2
                -   return <div className="banner">Checkout</div>
                +   return (
                +     <div className="banner">
                +       Checkout <small>v2</small>
                +     </div>
                +   )""");
        assertThat(Files.readString(banner)).isEqualTo(
                "export function Banner() {\n  return (\n    <div className=\"banner\">\n      Checkout <small>v2</small>\n    </div>\n  )\n}\n");
    }

    @Test
    void severalChangesAreMadeInOrderOrNotAtAll() throws IOException {
        Path other = workspace.resolve("checkout/README.md");
        Files.writeString(other, "# Checkout\n");
        String before = Files.readString(banner);

        // the last change does not fit, so the first two are not made either
        assertThatThrownBy(() -> files.edit(List.of(
                change("checkout/src/Banner.tsx", "Checkout", "Cart"),
                change("checkout/README.md", "# Checkout", "# Cart"),
                change("checkout/src/Banner.tsx", "no such text", "x"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("old_string was not found");
        assertThat(Files.readString(banner)).isEqualTo(before);
        assertThat(Files.readString(other)).isEqualTo("# Checkout\n");

        // a later change sees what an earlier one did to the same file
        String report = files.edit(List.of(
                change("checkout/src/Banner.tsx", "Checkout", "Cart"),
                change("checkout/src/Banner.tsx", "Cart</div>", "Basket</div>"),
                change("checkout/README.md", "# Checkout", "# Basket")));

        assertThat(Files.readString(banner)).contains(">Basket</div>");
        assertThat(Files.readString(other)).isEqualTo("# Basket\n");
        assertThat(report).contains("Edited checkout/src/Banner.tsx: 2 places changed")
                .contains("Edited checkout/README.md: 1 place changed");
    }

    @Test
    void anEditNeedsAFileThatExists() {
        assertThatThrownBy(() -> files.edit(List.of(change("checkout/src/New.tsx", "a", "b"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("checkout/src/New.tsx does not exist. Use write_file to create a file.");
        assertThatThrownBy(() -> files.edit(List.of())).hasMessageContaining("Nothing to change");
    }

    @Test
    void writingCreatesAFileWithItsFoldersOrReplacesOne() throws IOException {
        assertThat(files.write("checkout/src/components/Details.tsx", "export const Details = () => null\n"))
                .isEqualTo("Created checkout/src/components/Details.tsx with 1 line.");
        assertThat(Files.readString(workspace.resolve("checkout/src/components/Details.tsx")))
                .isEqualTo("export const Details = () => null\n");

        assertThat(files.write("checkout/src/Banner.tsx", "one\ntwo\n"))
                .isEqualTo("Replaced checkout/src/Banner.tsx: it had 3 lines and now has 2.");
        assertThatThrownBy(() -> files.write("checkout/src", "x")).hasMessageContaining("is a folder");
        assertThatThrownBy(() -> files.write("checkout/a.txt", null)).hasMessageContaining("content is missing");
    }

    // ── staying inside the workspace folder ──────────────────────────────────

    @Test
    void nothingOutsideTheWorkspaceFolderIsReadOrChanged() throws IOException {
        Path outside = temp.resolve("secret.txt");
        Files.writeString(outside, "do not touch\n");

        for (String path : List.of(outside.toString(), "../secret.txt", "checkout/../../secret.txt")) {
            assertThatThrownBy(() -> files.read(path, null, null)).as(path)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("read_file only works on files inside the workspace folder")
                    .hasMessageContaining("use triage_run_command");
            assertThatThrownBy(() -> files.write(path, "changed")).as(path).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> files.edit(List.of(change(path, "do not touch", "changed")))).as(path)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(files.writable(path)).as(path).isFalse();
        }
        assertThat(Files.readString(outside)).isEqualTo("do not touch\n");
        assertThat(files.writable("checkout/src/Banner.tsx")).isTrue();
        assertThat(files.writable("checkout/src/NotThereYet.tsx")).isTrue();
        assertThat(files.writable("")).isFalse();
        assertThat(files.writable(workspace.toString())).as("the folder itself").isFalse();
    }

    @Test
    void aLinkThatLeavesTheWorkspaceFolderIsNotFollowed() throws IOException {
        Path outside = Files.createDirectories(temp.resolve("elsewhere"));
        Files.writeString(outside.resolve("notes.txt"), "outside\n");
        Files.createSymbolicLink(workspace.resolve("checkout/link"), outside);

        assertThatThrownBy(() -> files.read("checkout/link/notes.txt", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("inside the workspace folder");
        assertThatThrownBy(() -> files.write("checkout/link/new.txt", "x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(outside.resolve("new.txt")).doesNotExist();
    }

    @Test
    void gitsOwnFilesAreLeftAlone() throws IOException {
        Files.createDirectories(workspace.resolve("checkout/.git/hooks"));

        assertThatThrownBy(() -> files.write("checkout/.git/hooks/pre-commit", "#!/bin/sh\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("write_file leaves git's own files alone. Use a git command instead.");
        assertThat(files.writable("checkout/.git/config")).isFalse();
        // a file that only starts the same way is an ordinary file
        assertThat(files.write("checkout/.gitignore", "target/\n")).startsWith("Created checkout/.gitignore");
    }

    /** A workspace that is only a folder: the file tools ask for nothing else. */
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
