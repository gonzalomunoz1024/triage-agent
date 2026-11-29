package com.triage.agent.devin.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.TriagePrompt;

/**
 * Turns gathered evidence into plain messages, for a connection to Devin that does not allow file
 * uploads (a company gateway may route only sessions and messages). Each file becomes a section;
 * sections are packed into messages of a bounded size. When everything does not fit, the files that
 * matter most for a diagnosis go first and get the largest share: the logs of a crashed run, warning
 * events and pod descriptions before listings. What did not fit is named in the last message, so
 * Devin can ask for it.
 */
final class InlineEvidence {

    /**
     * @param messages the messages to send, in order; the last one ends with the end-of-evidence line
     * @param leftOut  what could not be sent as text, each with the reason
     */
    record Result(List<String> messages, List<String> leftOut) {
    }

    private record Section(String title, String body) {
        int length() {
            return title.length() + body.length() + 24;
        }
    }

    static final String FENCE = "~~~~";
    /** Room kept in each message for the line it starts with. */
    private static final int HEADER_ROOM = 160;
    private static final int MIN_FILE_CHARS = 3_000;
    private static final int MAX_FILE_CHARS = 60_000;
    /** A repository gets at most this share of the room, so it cannot push the cluster evidence out. */
    private static final double REPO_SHARE = 0.4;

    private InlineEvidence() {
    }

    /**
     * @param items      what to send: cluster output, logs, the manifest and repository archives; anything
     *                   else is reported as left out
     * @param maxChars   room for all messages together
     * @param chunkChars room in one message
     */
    static Result build(Path folder, List<EvidenceItem> items, int maxChars, int chunkChars) throws IOException {
        List<String> leftOut = new ArrayList<>();
        List<Section> sections = new ArrayList<>();

        List<EvidenceItem> texts = items.stream().filter(InlineEvidence::isText)
                .sorted(Comparator.comparingInt(InlineEvidence::rank)).toList();
        List<EvidenceItem> repos = items.stream().filter(item -> item.kind() == EvidenceItem.Kind.REPOSITORY).toList();
        items.stream().filter(item -> item.kind() == EvidenceItem.Kind.IMAGE)
                .forEach(item -> leftOut.add(item.name() + " (an image cannot be sent as text)"));

        long repoRoom = repos.isEmpty() ? 0 : (long) (maxChars * REPO_SHARE);
        long room = maxChars - repoRoom;
        double weights = texts.stream().mapToDouble(InlineEvidence::weight).sum();
        for (EvidenceItem item : texts) {
            if (room < MIN_FILE_CHARS / 2) {
                leftOut.add(item.name() + " (no room left)");
                continue;
            }
            int share = (int) Math.max(MIN_FILE_CHARS, Math.min(MAX_FILE_CHARS, maxChars * (1 - (repos.isEmpty() ? 0
                    : REPO_SHARE)) * weight(item) / Math.max(1, weights)));
            String text = Files.readString(folder.resolve(item.name()));
            String body = clip(text.strip(), (int) Math.min(share, room), item.kind() == EvidenceItem.Kind.LOGS);
            sections.add(new Section(item.name() + ": " + item.description(), body));
            room -= body.length();
        }
        for (EvidenceItem repo : repos) {
            repoRoom = addRepository(folder.resolve(repo.name()), repoRoom, sections, leftOut);
        }
        return new Result(pack(sections, leftOut, chunkChars), List.copyOf(leftOut));
    }

    private static boolean isText(EvidenceItem item) {
        return item.kind() == EvidenceItem.Kind.CLUSTER || item.kind() == EvidenceItem.Kind.LOGS
                || item.kind() == EvidenceItem.Kind.MANIFEST;
    }

    /** Lower goes first. */
    private static int rank(EvidenceItem item) {
        String name = item.name();
        if (item.kind() == EvidenceItem.Kind.MANIFEST) {
            return 0;
        }
        if (name.contains("events-warnings")) {
            return 1;
        }
        if (name.contains("logs-previous")) {
            return 2;
        }
        if (name.contains("describe-pod")) {
            return 3;
        }
        if (item.kind() == EvidenceItem.Kind.LOGS) {
            return 4;
        }
        if (name.contains("configmap-") || name.contains("describe-") || name.contains("rollout-history")) {
            return 6;
        }
        if (name.matches(".*\\d-(pods|events|workloads|services-routes|quotas|top-pods)\\.txt")) {
            return 8;
        }
        return 5;
    }

    private static double weight(EvidenceItem item) {
        return switch (rank(item)) {
            case 0 -> 1.0;
            case 1, 3 -> 2.0;
            case 2 -> 3.0;
            case 4 -> 2.5;
            case 8 -> 0.7;
            default -> 1.2;
        };
    }

    /** The files of one repository archive, each a section, until the room is used. Returns the room left. */
    private static long addRepository(Path archive, long room, List<Section> sections, List<String> leftOut)
            throws IOException {
        int left = 0;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            for (Enumeration<? extends ZipEntry> entries = zip.entries(); entries.hasMoreElements();) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                if (room < 500) {
                    left++;
                    continue;
                }
                String text;
                try (InputStream in = zip.getInputStream(entry)) {
                    text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                String body = clip(text.strip(), (int) Math.min(MAX_FILE_CHARS, room), false);
                sections.add(new Section("repository file " + entry.getName(), body));
                room -= body.length();
            }
        }
        if (left > 0) {
            leftOut.add(left + " file(s) of " + archive.getFileName() + " (no room left; the repository is too large "
                    + "to send as text)");
        }
        return room;
    }

    /** Keeps the start of a text, or the end of a log, and says what was cut. */
    static String clip(String text, int max, boolean keepEnd) {
        if (text.length() <= max) {
            return text;
        }
        if (keepEnd) {
            int from = text.length() - max;
            int lineStart = text.indexOf('\n', from);
            String tail = lineStart < 0 || lineStart > from + 2_000 ? text.substring(from) : text.substring(lineStart + 1);
            String first = text.lines().findFirst().orElse("");
            return (first.startsWith("$ ") ? first + "\n" : "") + "[cut: the last " + tail.length() + " of "
                    + text.length() + " characters]\n" + tail;
        }
        return text.substring(0, max) + "\n[cut: the first " + max + " of " + text.length() + " characters]";
    }

    private static List<String> pack(List<Section> sections, List<String> leftOut, int chunkChars) {
        // a section larger than one message is continued in the next
        List<Section> pieces = new ArrayList<>();
        int bodyRoom = Math.max(1_000, chunkChars - 600);
        for (Section section : sections) {
            if (section.length() <= bodyRoom) {
                pieces.add(section);
                continue;
            }
            String rest = section.body();
            int part = 1;
            while (!rest.isEmpty()) {
                int take = Math.min(rest.length(), bodyRoom - section.title().length() - 40);
                int lineEnd = take < rest.length() ? rest.lastIndexOf('\n', take) : -1;
                if (lineEnd > take / 2) {
                    take = lineEnd + 1;
                }
                pieces.add(new Section(section.title() + (part == 1 ? "" : " (continued, part " + part + ")"),
                        rest.substring(0, take).stripTrailing()));
                rest = rest.substring(take);
                part++;
            }
        }

        List<StringBuilder> bodies = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (Section piece : pieces) {
            if (current.length() > 0 && current.length() + piece.length() > bodyRoom) {
                bodies.add(current);
                current = new StringBuilder();
            }
            current.append("### ").append(piece.title()).append('\n').append(FENCE).append('\n').append(piece.body())
                    .append('\n').append(FENCE).append("\n\n");
        }
        if (current.length() > 0 || bodies.isEmpty()) {
            bodies.add(current);
        }

        // what closes the evidence: what was left out, and the line Devin waits for. It may not push the
        // last message over the size, so it goes in a message of its own when it has to
        StringBuilder end = new StringBuilder();
        if (!leftOut.isEmpty()) {
            end.append("Not sent:\n");
            int listRoom = Math.max(500, chunkChars - 900);
            int listed = 0;
            for (String line : leftOut) {
                if (end.length() + line.length() + 3 > listRoom) {
                    break;
                }
                end.append("- ").append(line).append('\n');
                listed++;
            }
            if (listed < leftOut.size()) {
                end.append("- and ").append(leftOut.size() - listed).append(" more\n");
            }
            end.append("Ask for cluster output you still need with a ").append(TriagePrompt.REQUEST_BLOCK)
                    .append(" block.\n\n");
        }
        end.append(TriagePrompt.END_OF_EVIDENCE);
        if (bodies.get(bodies.size() - 1).length() + end.length() + HEADER_ROOM > chunkChars) {
            bodies.add(new StringBuilder());
        }

        List<String> messages = new ArrayList<>();
        for (int i = 0; i < bodies.size(); i++) {
            StringBuilder message = new StringBuilder("Evidence part ").append(i + 1).append(" of ")
                    .append(bodies.size()).append(", sent as text because files cannot be uploaded on this "
                            + "connection. Credentials are masked as [redacted].\n\n")
                    .append(bodies.get(i));
            if (i == bodies.size() - 1) {
                message.append(end);
            }
            messages.add(message.toString());
        }
        return messages;
    }
}
