package com.triage.agent.devin.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the commands Devin asks for in a message. The prompt tells Devin to put them in a fenced
 * block labelled {@code triage-request}, one command per line:
 *
 * <pre>
 * ```triage-request
 * oc logs checkout-7d9f8-abcde -c app --previous --tail 500
 * grep -rn "PRICING_URL" checkout-cd/
 * curl -sS -i --max-time 20 https://pricing.example.test/health
 * ```
 * </pre>
 *
 * Only that block is read: a command Devin merely mentions in its answer is never run. What kind
 * of command a line is, and whether it may run, is not decided here.
 */
public final class EvidenceRequestParser {

    /** The label Devin is told to use, and near misses that mean the same. */
    private static final Pattern BLOCK = Pattern.compile(
            "(?ms)^[ \\t]*(?:```|~~~)[ \\t]*(?:triage[-_ ]?requests?|oc[-_ ]?requests?)[ \\t]*\\r?\\n(.*?)^[ \\t]*(?:```|~~~)");

    /** Longer than this is not a command anybody typed, and more than the rules for commands read. */
    public static final int MAX_LINE_CHARS = 4_000;

    private EvidenceRequestParser() {
    }

    /**
     * Every command line asked for, in order, each once. A line that ends with a backslash goes on
     * in the next one, as in a shell. Blank lines and comments are left out, and so is a leading
     * {@code $} prompt. Empty when the message asks for none.
     */
    public static List<String> parse(String message) {
        List<String> lines = new ArrayList<>();
        if (message == null) {
            return lines;
        }
        Matcher block = BLOCK.matcher(message);
        while (block.find()) {
            StringBuilder joined = new StringBuilder();
            for (String raw : block.group(1).split("\\r?\\n")) {
                // the indentation of a line that goes on from the one before is not part of the command
                String part = joined.length() == 0 ? raw : raw.stripLeading();
                if (continues(part)) {
                    String kept = part.stripTrailing();
                    joined.append(kept.substring(0, kept.length() - 1).stripTrailing()).append(' ');
                    continue;
                }
                add(lines, joined.append(part).toString());
                joined.setLength(0);
            }
            // a backslash on the last line of the block has nothing to go on with
            add(lines, joined.toString());
        }
        return lines;
    }

    private static void add(List<String> lines, String raw) {
        String line = clean(raw);
        if (!line.isEmpty() && lines.size() < EvidenceRequest.MAX_COMMANDS && !lines.contains(line)) {
            lines.add(line);
        }
    }

    /** The line ends with one backslash that nothing escapes: the command goes on in the next line. */
    private static boolean continues(String raw) {
        String text = raw.stripTrailing();
        int slashes = 0;
        for (int i = text.length() - 1; i >= 0 && text.charAt(i) == '\\'; i--) {
            slashes++;
        }
        return slashes % 2 == 1;
    }

    /**
     * One line as a command line: trimmed, and without a leading {@code $} prompt. Empty for a blank
     * line or a comment.
     */
    public static String clean(String line) {
        String text = line == null ? "" : line.strip();
        if (text.startsWith("$ ")) {
            text = text.substring(2).strip();
        }
        return text.isEmpty() || text.startsWith("#") ? "" : text;
    }

    /**
     * One line as the words after {@code oc}. Empty for a blank line, a comment, or anything that is
     * not an oc command. A leading {@code $} prompt is ignored.
     */
    public static List<String> commandLine(String line) {
        String text = clean(line);
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> words = words(text);
        if (words.size() < 2 || !(words.get(0).equals("oc") || words.get(0).equals("kubectl"))) {
            return List.of();
        }
        return List.copyOf(words.subList(1, words.size()));
    }

    /**
     * Whether a shell would do more with this line than start one program with these words: a
     * pipe, a redirect, a second command, something it expands. Quoted text is only text.
     */
    public static boolean shellSyntax(String line) {
        if (line == null) {
            return false;
        }
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else if (quote == '"' && (c == '`' || c == '$' && i + 1 < line.length() && line.charAt(i + 1) == '(')) {
                    // a shell still runs these inside double quotes
                    return true;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '\\') {
                return true;
            } else if ("|;&<>`\n\r".indexOf(c) >= 0 || c == '$' && i + 1 < line.length()
                    && (line.charAt(i + 1) == '(' || line.charAt(i + 1) == '{'
                            || Character.isJavaIdentifierStart(line.charAt(i + 1)))) {
                return true;
            }
        }
        // a quote left open is nothing a plain command has
        return quote != 0;
    }

    /**
     * Splits on spaces, keeping quoted text together, as a shell would for a plain command. Nothing
     * is expanded: a pipe or a redirect stays a word.
     */
    public static List<String> words(String text) {
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean inWord = false;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    word.append(c);
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
                inWord = true;
            } else if (Character.isWhitespace(c)) {
                if (inWord) {
                    words.add(word.toString());
                    word.setLength(0);
                    inWord = false;
                }
            } else {
                word.append(c);
                inWord = true;
            }
        }
        if (inWord) {
            words.add(word.toString());
        }
        return words;
    }
}
