package com.triage.agent.workspace.application;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;

import com.triage.agent.workspace.ports.inbound.WorkspaceInboundPort;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Keeps the pictures a person attaches to a prompt as files in the workspace folder, under
 * {@code uploads}, so that the person and an agent can both call a picture by its path. Nothing is
 * taken on trust: what a picture is, is read from its first bytes, and its name is rewritten so it
 * can never lead out of the folder.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkspaceUploads {

    /** The folder inside the workspace folder. */
    public static final String FOLDER = "uploads";
    public static final int MAX_BYTES = 10 * 1024 * 1024;

    static final int MAX_NAME_CHARS = 48;
    private static final Pattern FILE_NAME = Pattern.compile("[a-z0-9][a-z0-9._-]{0,80}\\.(png|jpg|gif|webp)");
    private static final Pattern NOT_PLAIN = Pattern.compile("[^a-z0-9]+");
    /** Names a clipboard or a browser gives a picture that say nothing about it. */
    private static final Set<String> SAYS_NOTHING = Set.of("", "image", "img", "pasted", "pasted-image", "blob",
            "untitled", "unnamed", "clipboard", "download", "file", "screenshot", "picture", "photo");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss");

    private final WorkspaceInboundPort workspace;
    private final Clock clock;

    /** A picture as it arrives. */
    public record Incoming(String name, String dataUrl) {
    }

    /**
     * A picture as it was kept.
     *
     * @param file its name in the uploads folder
     */
    public record Kept(String file, String mimeType, long bytes) {

        /** Where it is, from the workspace folder down. */
        public String path() {
            return FOLDER + "/" + file;
        }
    }

    record Kind(String extension, String mimeType) {
    }

    private record Read(String name, Kind kind, byte[] bytes) {
    }

    /**
     * Saves every picture, or none of them.
     *
     * @throws IllegalArgumentException in words for the person, when one of them is not a picture this
     *                                  app takes
     */
    public List<Kept> save(List<Incoming> pictures) {
        // all of them are looked at before any is written
        List<Read> read = new ArrayList<>();
        for (Incoming picture : pictures) {
            read.add(read(picture));
        }
        if (read.isEmpty()) {
            return List.of();
        }
        Path folder = folder();
        List<Kept> kept = new ArrayList<>();
        try {
            Files.createDirectories(folder);
            LocalDateTime now = LocalDateTime.now(clock);
            for (Read picture : read) {
                String file = write(folder, baseName(picture.name(), now), picture.kind().extension(), picture.bytes());
                kept.add(new Kept(file, picture.kind().mimeType(), picture.bytes().length));
            }
        } catch (IOException e) {
            for (Kept written : kept) {
                try {
                    Files.deleteIfExists(folder.resolve(written.file()));
                } catch (IOException ignored) {
                    // the folder is the person's own; a leftover picture does no harm
                }
            }
            throw new IllegalStateException("Could not save a picture in " + folder + ": " + e.getMessage(), e);
        }
        log.info("pictures saved count={} folder={}", kept.size(), folder);
        return List.copyOf(kept);
    }

    /** The saved picture of that name, if there is one. A name that is not one of ours finds nothing. */
    public Optional<Path> find(String file) {
        if (file == null || !FILE_NAME.matcher(file).matches()) {
            return Optional.empty();
        }
        Path path = folder().resolve(file);
        return Files.isRegularFile(path) ? Optional.of(path) : Optional.empty();
    }

    /** The full path of a picture, from its path inside the workspace folder. */
    public Path locate(String path) {
        String file = path != null && path.startsWith(FOLDER + "/") ? path.substring(FOLDER.length() + 1) : "";
        if (!FILE_NAME.matcher(file).matches()) {
            throw new IllegalArgumentException("Not a picture in the uploads folder: " + path);
        }
        return folder().resolve(file);
    }

    /** The type to serve a saved picture as, from its name. */
    public static String mimeTypeOf(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".png") ? "image/png"
                : name.endsWith(".jpg") ? "image/jpeg"
                : name.endsWith(".gif") ? "image/gif"
                : "image/webp";
    }

    private Path folder() {
        return workspace.directory().resolve(FOLDER);
    }

    private static Read read(Incoming picture) {
        String name = picture == null || picture.name() == null ? "" : picture.name().strip();
        String called = name.isEmpty() ? "A picture" : name;
        String dataUrl = picture == null ? null : picture.dataUrl();
        int comma = dataUrl == null ? -1 : dataUrl.indexOf(',');
        if (comma < 0 || !dataUrl.startsWith("data:") || !dataUrl.substring(0, comma).endsWith(";base64")) {
            throw new IllegalArgumentException(called + " did not arrive as a picture.");
        }
        // four characters carry three bytes: refuse what is too large before it is decoded
        if (dataUrl.length() - comma - 1 > (long) MAX_BYTES / 3 * 4 + 8) {
            throw new IllegalArgumentException(called + " is larger than 10 MB.");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1).getBytes(StandardCharsets.ISO_8859_1));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(called + " did not arrive whole.");
        }
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException(called + " is larger than 10 MB.");
        }
        Kind kind = kindOf(bytes);
        if (kind == null) {
            throw new IllegalArgumentException(called + " is not a PNG, JPEG, GIF or WebP picture.");
        }
        return new Read(name, kind, bytes);
    }

    /** What the bytes are, whatever the sender called them. */
    static Kind kindOf(byte[] bytes) {
        if (starts(bytes, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A)) {
            return new Kind("png", "image/png");
        }
        if (starts(bytes, 0xFF, 0xD8, 0xFF)) {
            return new Kind("jpg", "image/jpeg");
        }
        if (starts(bytes, 'G', 'I', 'F', '8', '7', 'a') || starts(bytes, 'G', 'I', 'F', '8', '9', 'a')) {
            return new Kind("gif", "image/gif");
        }
        if (starts(bytes, 'R', 'I', 'F', 'F') && bytes.length >= 12 && bytes[8] == 'W' && bytes[9] == 'E'
                && bytes[10] == 'B' && bytes[11] == 'P') {
            return new Kind("webp", "image/webp");
        }
        return null;
    }

    private static boolean starts(byte[] bytes, int... first) {
        if (bytes.length < first.length) {
            return false;
        }
        for (int i = 0; i < first.length; i++) {
            if ((bytes[i] & 0xFF) != first[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * A name that is easy to type and cannot leave the folder: the person's own name for the file in
     * small letters, digits and dashes, or the time it came for one that says nothing.
     */
    static String baseName(String original, LocalDateTime now) {
        String name = original == null ? "" : original.strip();
        // only the last part of a path, whichever way its slashes lean
        name = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1);
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        String plain = NOT_PLAIN.matcher(name.toLowerCase(Locale.ROOT)).replaceAll("-");
        plain = plain.replaceAll("^-+|-+$", "");
        if (plain.length() > MAX_NAME_CHARS) {
            plain = plain.substring(0, MAX_NAME_CHARS).replaceAll("-+$", "");
        }
        return SAYS_NOTHING.contains(plain) ? "pasted-" + STAMP.format(now) : plain;
    }

    /**
     * Writes under a name nobody has yet: the name itself, or the name with the next number after it.
     * Two pictures never differ only in what comes after the dot, so a name without it is enough to
     * say which one is meant.
     */
    private static String write(Path folder, String base, String extension, byte[] bytes) throws IOException {
        Set<String> taken;
        try (Stream<Path> files = Files.list(folder)) {
            taken = files.map(file -> withoutExtension(file.getFileName().toString())).collect(Collectors.toSet());
        }
        for (int number = 1; number < 10_000; number++) {
            String name = number == 1 ? base : base + "-" + number;
            if (taken.contains(name)) {
                continue;
            }
            String file = name + "." + extension;
            try {
                Files.write(folder.resolve(file), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                return file;
            } catch (FileAlreadyExistsException justTaken) {
                // somebody else was quicker: the next number
            }
        }
        throw new IOException("too many pictures are called " + base);
    }

    private static String withoutExtension(String file) {
        int dot = file.lastIndexOf('.');
        return dot > 0 ? file.substring(0, dot) : file;
    }
}
