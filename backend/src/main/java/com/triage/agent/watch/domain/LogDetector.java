package com.triage.agent.watch.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the trouble in what a container logged: lines written at an error level, exceptions and
 * panics with the stack trace that follows them, and lines that match one of the person's own patterns.
 *
 * <p>A line that names its level is believed: "INFO retrying after error" is not an error. A line
 * without a level counts only when it starts the way an exception, a traceback or a panic does.
 */
public final class LogDetector {

    /**
     * Trouble found in a run of lines.
     *
     * @param kind    {@link Signal#ERROR} or {@link Signal#PATTERN}
     * @param title   the line to show for it
     * @param key     what makes two findings the same fault, with the numbers and ids that change taken out
     * @param stack   a stack trace came with it
     * @param first   the index of its first line in what was given
     * @param last    the index of its last line
     * @param lines   its lines, cut to {@link #MAX_LINES}
     */
    public record Found(String kind, String title, String key, boolean stack, int first, int last, Instant at,
            List<String> lines) {
    }

    public static final int MAX_LINES = 14;
    static final int MAX_TITLE_CHARS = 180;
    static final int MAX_KEY_CHARS = 180;
    /** A level is looked for at the start of a line, where a logger writes it, not in the message. */
    private static final int LEVEL_WITHIN = 100;

    private static final Pattern LEVEL_WORD = Pattern.compile(
            "(?<![A-Za-z])(TRACE|DEBUG|INFO|NOTICE|WARN|WARNING|ERROR|ERR|FATAL|SEVERE|CRITICAL|CRIT|PANIC|EMERG)(?![A-Za-z])");
    private static final Pattern LEVEL_FIELD = Pattern.compile(
            "(?i)(?:\"(?:level|severity|lvl|loglevel|log\\.level)\"\\s*:\\s*\"|\\b(?:level|severity|lvl)=\"?)([a-z]+)");
    /** {@code error: ...} or {@code [error] ...} at the very start, in any case. */
    private static final Pattern LEVEL_START = Pattern.compile("(?i)^\\[?(error|fatal|panic|critical)\\]?[:\\s]");
    /** How Kubernetes components log: a letter for the level, then the month and day. */
    private static final Pattern KLOG = Pattern.compile("^([IWEF])\\d{4} \\d\\d:\\d\\d:\\d\\d");

    /** Lines that start an exception, a traceback or a panic, whatever level they were logged at. */
    private static final Pattern HEAD = Pattern.compile(
            "^(?:Exception in thread \"[^\"]*\" )?[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)+(?:Exception|Error|Throwable)\\b"
                    + "|^Caused by: |^Traceback \\(most recent call last\\)|^panic: |^fatal error: "
                    + "|^Unhandled\\w* ?[Rr]ejection|^Uncaught |^[A-Z][A-Za-z]*(?:Error|Exception): ");
    private static final Pattern TRACEBACK = Pattern.compile("^Traceback \\(most recent call last\\)");
    /** Lines that belong to the trouble above them: stack frames, causes, goroutine dumps. */
    private static final Pattern CONTINUES = Pattern.compile(
            "^\\s+\\S|^Caused by: |^\\.\\.\\. \\d+ |^goroutine \\d+ \\[|^\\S+\\(.*\\)$|^created by ");
    private static final Pattern FRAME = Pattern.compile(
            "^\\s+at \\S|^\\s+File \"|^goroutine \\d+ \\[|^\\s+\\S+\\.go:\\d+|^Caused by: |^\\s*\\.\\.\\. \\d+ ");

    private static final Pattern JSON_MESSAGE = Pattern.compile(
            "\"(?:msg|message)\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){1,400})\"");
    private static final Pattern UUID = Pattern.compile(
            "(?i)\\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\b");
    /** A run of hex digits that holds both a digit and a letter, long enough not to be a word. */
    private static final Pattern HEX = Pattern.compile(
            "(?i)\\b(?:0x[0-9a-f]+|(?=[0-9a-f]{6,}\\b)(?=[a-f]*\\d)(?=\\d*[a-f])[0-9a-f]+)\\b");
    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private enum Level {
        ERROR, OTHER, NONE
    }

    private LogDetector() {
    }

    /** Whether one line, on its own, reads as an error. */
    public static boolean isError(String text) {
        Level level = level(text);
        return level == Level.ERROR || (level == Level.NONE && HEAD.matcher(text).find());
    }

    /**
     * @param lines    what one container wrote, in the order it wrote it
     * @param patterns the person's own patterns, already compiled
     */
    public static List<Found> detect(List<LogLine> lines, List<Pattern> patterns) {
        List<Found> found = new ArrayList<>();
        int i = 0;
        while (i < lines.size()) {
            LogLine line = lines.get(i);
            String text = line.text();
            if (!isError(text)) {
                Pattern matched = matching(text, patterns);
                if (matched != null) {
                    found.add(new Found(Signal.PATTERN, title(text), matched.pattern() + "|" + normalize(message(text)),
                            false, i, i, line.at(), List.of(text)));
                }
                i++;
                continue;
            }
            // the trouble, and what follows it for as long as it reads as a part of it
            List<String> kept = new ArrayList<>(List.of(text));
            boolean stack = false;
            boolean traceback = TRACEBACK.matcher(text).find();
            String title = text;
            int last = i;
            int next = i + 1;
            while (next < lines.size()) {
                String following = lines.get(next).text();
                // the exception a logger prints under its own line belongs to that line
                boolean continues = level(following) == Level.NONE
                        && (CONTINUES.matcher(following).find() || HEAD.matcher(following).find());
                if (!continues) {
                    // a Python traceback ends with the line that names the exception, which is the one to show
                    if (traceback && level(following) == Level.NONE && !following.isBlank()) {
                        title = following;
                        add(kept, following);
                        last = next;
                    }
                    break;
                }
                stack |= FRAME.matcher(following).find();
                if (traceback && !following.isEmpty() && !Character.isWhitespace(following.charAt(0))
                        && !TRACEBACK.matcher(following).find()) {
                    // under the frames of a traceback stands the exception itself
                    title = following;
                }
                add(kept, following);
                last = next;
                next++;
            }
            found.add(new Found(Signal.ERROR, title(title), normalize(message(title)), stack || traceback, i, last,
                    line.at(), kept));
            i = last + 1;
        }
        return found;
    }

    private static void add(List<String> kept, String line) {
        if (kept.size() < MAX_LINES) {
            kept.add(line);
        }
    }

    private static Pattern matching(String text, List<Pattern> patterns) {
        for (Pattern pattern : patterns) {
            if (pattern.matcher(text).find()) {
                return pattern;
            }
        }
        return null;
    }

    private static Level level(String text) {
        String start = text.length() > LEVEL_WITHIN ? text.substring(0, LEVEL_WITHIN) : text;
        if (text.startsWith("{")) {
            // a structured line names its level in a field, wherever that field is
            Matcher field = LEVEL_FIELD.matcher(text);
            if (field.find()) {
                return isErrorWord(field.group(1)) ? Level.ERROR : Level.OTHER;
            }
        }
        Matcher klog = KLOG.matcher(start);
        if (klog.find()) {
            return "EF".contains(klog.group(1)) ? Level.ERROR : Level.OTHER;
        }
        if (LEVEL_START.matcher(start).find()) {
            return Level.ERROR;
        }
        // "level=info msg=..." and "INFO ...": whichever the line says first is its level
        Matcher field = LEVEL_FIELD.matcher(start);
        Matcher word = LEVEL_WORD.matcher(start);
        boolean hasField = field.find();
        boolean hasWord = word.find();
        if (hasField && (!hasWord || field.start() < word.start())) {
            return isErrorWord(field.group(1)) ? Level.ERROR : Level.OTHER;
        }
        if (hasWord) {
            return isErrorWord(word.group(1)) ? Level.ERROR : Level.OTHER;
        }
        return Level.NONE;
    }

    private static boolean isErrorWord(String word) {
        return switch (word.toLowerCase(Locale.ROOT)) {
            case "error", "err", "fatal", "severe", "critical", "crit", "panic", "emerg", "emergency", "alert" -> true;
            default -> false;
        };
    }

    /** The message of a structured line, or the line itself. */
    private static String message(String text) {
        if (text.startsWith("{")) {
            Matcher json = JSON_MESSAGE.matcher(text);
            if (json.find()) {
                return json.group(1);
            }
        }
        return text;
    }

    private static String title(String text) {
        String flat = SPACES.matcher(message(text)).replaceAll(" ").strip();
        return flat.length() > MAX_TITLE_CHARS ? flat.substring(0, MAX_TITLE_CHARS - 1) + "…" : flat;
    }

    /**
     * The line with what changes from one occurrence to the next taken out (ids, addresses, counts),
     * so that "order 4711 failed" and "order 4712 failed" are one fault.
     */
    public static String normalize(String text) {
        String result = UUID.matcher(text).replaceAll("<id>");
        result = HEX.matcher(result).replaceAll("<hex>");
        result = DIGITS.matcher(result).replaceAll("#");
        result = SPACES.matcher(result).replaceAll(" ").strip().toLowerCase(Locale.ROOT);
        return result.length() > MAX_KEY_CHARS ? result.substring(0, MAX_KEY_CHARS) : result;
    }
}
