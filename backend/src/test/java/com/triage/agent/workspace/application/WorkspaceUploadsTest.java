package com.triage.agent.workspace.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.triage.agent.workspace.domain.RepoBranches;
import com.triage.agent.workspace.domain.RepoPlan;
import com.triage.agent.workspace.domain.RepoResult;
import com.triage.agent.workspace.domain.WorkspaceStatus;
import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import reactor.core.publisher.Mono;

/** Pictures attached to a prompt become files in the workspace folder that both sides can name. */
class WorkspaceUploadsTest {

    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R'};
    static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0, 16, 'J', 'F', 'I', 'F'};
    static final byte[] GIF = "GIF89a-and-the-rest".getBytes(StandardCharsets.ISO_8859_1);
    static final byte[] WEBP = "RIFF\u0010\u0000\u0000\u0000WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1);

    @TempDir
    Path temp;

    private Path workspace;
    private WorkspaceUploads uploads;

    @BeforeEach
    void setUp() {
        workspace = temp.resolve("triage-workspace");
        uploads = new WorkspaceUploads(new FolderOnly(workspace),
                Clock.fixed(Instant.parse("2026-11-29T10:15:00Z"), ZoneOffset.UTC));
    }

    static String dataUrl(String type, byte[] bytes) {
        return "data:" + type + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }

    private static WorkspaceUploads.Incoming png(String name) {
        return new WorkspaceUploads.Incoming(name, dataUrl("image/png", PNG));
    }

    private List<String> filesInUploads() throws IOException {
        Path folder = workspace.resolve("uploads");
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void aPictureIsSavedUnderItsOwnNameInPlainLetters() throws IOException {
        List<WorkspaceUploads.Kept> kept = uploads.save(List.of(png("Screenshot 2026-11-28 at 6.14.02 PM.png")));

        assertThat(kept).singleElement().satisfies(picture -> {
            assertThat(picture.file()).isEqualTo("screenshot-2026-11-28-at-6-14-02-pm.png");
            assertThat(picture.path()).isEqualTo("uploads/screenshot-2026-11-28-at-6-14-02-pm.png");
            assertThat(picture.mimeType()).isEqualTo("image/png");
            assertThat(picture.bytes()).isEqualTo(PNG.length);
        });
        assertThat(Files.readAllBytes(workspace.resolve("uploads/screenshot-2026-11-28-at-6-14-02-pm.png"))).isEqualTo(PNG);
    }

    @Test
    void aPastedPictureIsNamedAfterTheTimeItCame() {
        // a clipboard calls every picture image.png, which says nothing
        assertThat(uploads.save(List.of(png("image.png"), png(""), png(null))))
                .extracting(WorkspaceUploads.Kept::file)
                .containsExactly("pasted-2026-11-29-101500.png", "pasted-2026-11-29-101500-2.png",
                        "pasted-2026-11-29-101500-3.png");
    }

    @Test
    void aSecondPictureOfTheSameNameGetsANumberAndTheFirstIsLeftAlone() throws IOException {
        uploads.save(List.of(png("login-error.png")));
        List<WorkspaceUploads.Kept> second = uploads.save(List.of(
                new WorkspaceUploads.Incoming("login-error.png", dataUrl("image/jpeg", JPEG))));

        assertThat(second).singleElement().extracting(WorkspaceUploads.Kept::file).isEqualTo("login-error-2.jpg");
        assertThat(Files.readAllBytes(workspace.resolve("uploads/login-error.png"))).isEqualTo(PNG);
        assertThat(filesInUploads()).containsExactly("login-error-2.jpg", "login-error.png");
    }

    @Test
    void whatAPictureIsComesFromItsBytesNotFromWhatItIsCalled() {
        List<WorkspaceUploads.Kept> kept = uploads.save(List.of(
                new WorkspaceUploads.Incoming("photo-of-the-rack.png", dataUrl("image/png", JPEG)),
                new WorkspaceUploads.Incoming("spinner.png", dataUrl("image/png", GIF)),
                new WorkspaceUploads.Incoming("diagram", dataUrl("application/octet-stream", WEBP))));

        assertThat(kept).extracting(WorkspaceUploads.Kept::file, WorkspaceUploads.Kept::mimeType).containsExactly(
                org.assertj.core.groups.Tuple.tuple("photo-of-the-rack.jpg", "image/jpeg"),
                org.assertj.core.groups.Tuple.tuple("spinner.gif", "image/gif"),
                org.assertj.core.groups.Tuple.tuple("diagram.webp", "image/webp"));
    }

    @Test
    void somethingThatIsNotAPictureIsRefusedInWordsAndNothingIsSaved() throws IOException {
        WorkspaceUploads.Incoming script = new WorkspaceUploads.Incoming("notes.png",
                dataUrl("image/png", "#!/bin/sh\nrm -rf ~\n".getBytes(StandardCharsets.UTF_8)));

        assertThatThrownBy(() -> uploads.save(List.of(png("fine.png"), script)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("notes.png is not a PNG, JPEG, GIF or WebP picture.");
        // the good one that came with it is not kept either: the message was not sent
        assertThat(filesInUploads()).isEmpty();

        assertThatThrownBy(() -> uploads.save(List.of(new WorkspaceUploads.Incoming("x.png", "not a data url"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("x.png did not arrive as a picture.");
        assertThatThrownBy(() -> uploads.save(List.of(new WorkspaceUploads.Incoming("x.png", "data:image/png;base64,@@@"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("x.png did not arrive whole.");
        assertThatThrownBy(() -> uploads.save(List.of(new WorkspaceUploads.Incoming(null, "data:image/svg+xml,<svg/>"))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("A picture did not arrive as a picture.");
    }

    @Test
    void aPictureOverTenMegabytesIsRefused() throws IOException {
        byte[] large = new byte[WorkspaceUploads.MAX_BYTES + 1];
        System.arraycopy(PNG, 0, large, 0, PNG.length);

        assertThatThrownBy(() -> uploads.save(List.of(new WorkspaceUploads.Incoming("wall.png", dataUrl("image/png", large)))))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("wall.png is larger than 10 MB.");
        assertThat(filesInUploads()).isEmpty();
    }

    @Test
    void aNameCannotLeadOutOfTheFolder() throws IOException {
        List<WorkspaceUploads.Kept> kept = uploads.save(List.of(png("../../.ssh/authorized_keys.png"),
                png("C:\\Users\\me\\Desktop\\Error Dialog.PNG"), png("..png"), png("/etc/passwd")));

        assertThat(kept).extracting(WorkspaceUploads.Kept::file).containsExactly("authorized-keys.png",
                "error-dialog.png", "pasted-2026-11-29-101500.png", "passwd.png");
        assertThat(filesInUploads()).hasSize(4);
        try (Stream<Path> everything = Files.walk(temp)) {
            assertThat(everything.filter(Files::isRegularFile).map(Path::getParent).distinct())
                    .containsExactly(workspace.resolve("uploads"));
        }
    }

    @Test
    void aLongNameIsCutAndStaysReadable() {
        String name = WorkspaceUploads.baseName("The checkout page after the deploy of release 2026.11.4 with the banner "
                + "missing and the totals wrong.png", LocalDateTime.of(2026, 11, 29, 10, 15));

        assertThat(name).hasSizeLessThanOrEqualTo(WorkspaceUploads.MAX_NAME_CHARS)
                .startsWith("the-checkout-page-after-the-deploy").doesNotEndWith("-");
    }

    @Test
    void aSavedPictureIsFoundByItsNameAndNothingElseIs() throws IOException {
        String file = uploads.save(List.of(png("login-error.png"))).get(0).file();
        Files.writeString(workspace.resolve("secret.txt"), "not for the page");
        Files.writeString(workspace.resolve("uploads/notes.txt"), "not a picture");

        assertThat(uploads.find(file)).contains(workspace.resolve("uploads/login-error.png"));
        assertThat(uploads.find("missing.png")).isEmpty();
        assertThat(uploads.find("../secret.txt")).isEmpty();
        assertThat(uploads.find("notes.txt")).isEmpty();
        assertThat(uploads.find("..%2Fsecret.png")).isEmpty();
        assertThat(uploads.find(null)).isEmpty();
    }

    @Test
    void aPathIsOnlyLocatedInsideTheUploadsFolder() {
        assertThat(uploads.locate("uploads/login-error.png")).isEqualTo(workspace.resolve("uploads/login-error.png"));
        assertThatThrownBy(() -> uploads.locate("uploads/../../etc/passwd")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uploads.locate("checkout/logo.png")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> uploads.locate(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theFolderIsMadeOnTheFirstPictureAndNotBefore() {
        assertThat(uploads.save(List.of())).isEmpty();
        assertThat(workspace.resolve("uploads")).doesNotExist();

        uploads.save(List.of(png("a.png")));
        assertThat(workspace.resolve("uploads")).isDirectory();
    }

    /** A workspace that is only a folder: keeping pictures asks for nothing else. */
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
