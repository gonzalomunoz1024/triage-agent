package com.triage.agent.devin.application;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import com.triage.agent.shared.OutputRedactor;

/**
 * Zips a repository checkout so it can be uploaded to Devin. It leaves out version-control data,
 * build output, dependencies, keystores and private keys, masks credentials in text files with the
 * same redactor used for cluster output, and adds a {@code PACKAGING.md} that lists what was left
 * out, so Devin knows the archive is not the whole story. An archive that would be larger than one
 * upload may be is split into parts, which unzip into the same folder.
 */
class RepoPackager {

    /** @param archives the parts written, in order; usually one */
    record Result(List<Path> archives, long bytes, int files, int skipped, int redactedFiles) {
    }

    static class TooLargeException extends RuntimeException {
        TooLargeException(String message) {
            super(message);
        }
    }

    static final String REPORT = "PACKAGING.md";

    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "node_modules", "build", "target", "dist", ".gradle",
            ".idea", ".vscode", "out", "__pycache__", ".venv", "venv", ".terraform", "coverage");
    private static final Set<String> SECRET_EXTENSIONS = Set.of("jks", "p12", "pfx", "keystore", "truststore", "key",
            "der", "kdbx", "gpg", "asc");
    private static final Set<String> SECRET_NAMES = Set.of(".env", "id_rsa", "id_ed25519", "id_ecdsa", ".npmrc",
            ".netrc", "credentials", ".git-credentials", "kubeconfig");
    private static final Set<String> BINARY_EXTENSIONS = Set.of("jar", "war", "ear", "class", "zip", "gz", "tgz", "tar",
            "png", "jpg", "jpeg", "gif", "ico", "pdf", "so", "dylib", "dll", "exe", "bin", "woff", "woff2", "ttf");

    private final long maxFileBytes;
    private final long maxArchiveBytes;
    private final long maxPartBytes;
    private final UnaryOperator<String> redactMore;

    /**
     * @param maxArchiveBytes most text taken from one repository
     * @param maxPartBytes    largest single zip; a new part starts before this is reached
     * @param redactMore      masks whatever else the user wants hidden, after credentials are masked
     */
    RepoPackager(long maxFileBytes, long maxArchiveBytes, long maxPartBytes, UnaryOperator<String> redactMore) {
        this.maxFileBytes = maxFileBytes;
        this.maxArchiveBytes = maxArchiveBytes;
        this.maxPartBytes = maxPartBytes;
        this.redactMore = redactMore;
    }

    /** The zip being written, and the parts finished before it. */
    private final class Parts implements AutoCloseable {
        final IntFunction<Path> pathOf;
        final List<Path> written = new ArrayList<>();
        private CountingStream counter;
        private ZipOutputStream zip;

        Parts(IntFunction<Path> pathOf) {
            this.pathOf = pathOf;
        }

        ZipOutputStream zip() throws IOException {
            // a new part starts while there is still room for the largest file that may follow
            long threshold = Math.max(maxPartBytes / 2, maxPartBytes - maxFileBytes);
            if (zip != null && counter.count >= threshold) {
                zip.close();
                zip = null;
            }
            if (zip == null) {
                Path path = pathOf.apply(written.size() + 1);
                counter = new CountingStream(Files.newOutputStream(path));
                zip = new ZipOutputStream(counter);
                written.add(path);
            }
            return zip;
        }

        @Override
        public void close() throws IOException {
            if (zip != null) {
                zip.close();
                zip = null;
            }
        }
    }

    private static final class CountingStream extends java.io.FilterOutputStream {
        long count;

        CountingStream(OutputStream out) {
            super(out);
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            out.write(bytes, offset, length);
            count += length;
        }
    }

    /** @param partPath where part 1, 2, ... is written */
    Result pack(Path checkout, String label, IntFunction<Path> partPath) throws IOException {
        List<String> skipped = new ArrayList<>();
        List<String> redacted = new ArrayList<>();
        int[] files = {0};
        long[] total = {0};
        Parts parts = new Parts(partPath);

        try (parts) {
            Files.walkFileTree(checkout, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(checkout) && SKIPPED_DIRS.contains(dir.getFileName().toString())) {
                        if (!dir.getFileName().toString().equals(".git")) {
                            skipped.add(relative(checkout, dir) + "/ (build output or dependencies)");
                        }
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (!attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    String path = relative(checkout, file);
                    String reason = skipReason(file, attrs.size());
                    if (reason != null) {
                        skipped.add(path + " (" + reason + ")");
                        return FileVisitResult.CONTINUE;
                    }
                    byte[] content = Files.readAllBytes(file);
                    String text = asText(content);
                    if (text == null) {
                        skipped.add(path + " (binary)");
                        return FileVisitResult.CONTINUE;
                    }
                    if (text.contains("PRIVATE KEY-----")) {
                        skipped.add(path + " (contains a private key)");
                        return FileVisitResult.CONTINUE;
                    }
                    String masked = redactMore.apply(OutputRedactor.redact(text));
                    if (!masked.equals(text)) {
                        redacted.add(path);
                    }
                    byte[] bytes = masked.getBytes(StandardCharsets.UTF_8);
                    total[0] += bytes.length;
                    if (total[0] > maxArchiveBytes) {
                        throw new TooLargeException(label + " is larger than " + (maxArchiveBytes / (1024 * 1024))
                                + " MB of text even without build output. Name a smaller branch or raise "
                                + "triage.devin.evidence.max-repo-megabytes.");
                    }
                    ZipOutputStream zip = parts.zip();
                    zip.putNextEntry(new ZipEntry(label + "/" + path));
                    zip.write(bytes);
                    zip.closeEntry();
                    files[0]++;
                    return FileVisitResult.CONTINUE;
                }
            });

            ZipOutputStream zip = parts.zip();
            StringBuilder report = new StringBuilder("# ").append(label).append(" as packaged by Triage Agent\n\n")
                    .append("This is a copy of the repository's files, uploaded because Devin may not have access to "
                            + "the repository. It is not a git checkout.\n\n")
                    .append("- files included: ").append(files[0]).append('\n')
                    .append("- files where credentials were masked as [redacted]: ").append(redacted.size()).append('\n')
                    .append("- files left out: ").append(skipped.size()).append("\n")
                    .append(parts.written.size() > 1 ? "- this archive came in " + parts.written.size()
                            + " parts; unzip them into the same folder\n\n" : "\n");
            if (!redacted.isEmpty()) {
                report.append("## Masked\n");
                redacted.stream().limit(200).forEach(path -> report.append("- ").append(path).append('\n'));
                report.append('\n');
            }
            if (!skipped.isEmpty()) {
                report.append("## Left out\n");
                skipped.stream().limit(500).forEach(path -> report.append("- ").append(path).append('\n'));
            }
            zip.putNextEntry(new ZipEntry(label + "/" + REPORT));
            zip.write(report.toString().getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        } catch (IOException | RuntimeException e) {
            parts.close();
            for (Path written : parts.written) {
                Files.deleteIfExists(written);
            }
            throw e;
        }
        long bytes = 0;
        for (Path written : parts.written) {
            bytes += Files.size(written);
        }
        return new Result(List.copyOf(parts.written), bytes, files[0], skipped.size(), redacted.size());
    }

    private String skipReason(Path file, long size) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1);
        if (SECRET_NAMES.contains(name) || name.startsWith(".env.") || SECRET_EXTENSIONS.contains(extension)) {
            return "may hold credentials";
        }
        if (BINARY_EXTENSIONS.contains(extension)) {
            return "binary";
        }
        if (size > maxFileBytes) {
            return "larger than " + (maxFileBytes / 1024) + " KB";
        }
        return null;
    }

    /** The bytes as UTF-8 text, or null when they are not text. */
    static String asText(byte[] content) {
        for (int i = 0; i < Math.min(content.length, 8000); i++) {
            if (content[i] == 0) {
                return null;
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(content)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static String relative(Path root, Path path) {
        return root.relativize(path).toString().replace('\\', '/');
    }
}
