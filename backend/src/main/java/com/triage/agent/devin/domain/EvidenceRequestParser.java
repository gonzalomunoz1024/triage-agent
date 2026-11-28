package com.triage.agent.devin.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the oc commands Devin asks for in a message. The prompt tells Devin to put them in a
 * fenced block labelled {@code triage-request}, one command per line:
 *
 * <pre>
 * ```triage-request
 * oc logs checkout-7d9f8-abcde -c app --previous --tail 500
 * oc get configmap checkout-config -o yaml
 * ```
 * </pre>
 *
 * Only that block is read: a command Devin merely mentions in its answer is never run.
 */
public final class EvidenceRequestParser {

    /** The label Devin is told to use, and near misses that mean the same. */
    private static final Pattern BLOCK = Pattern.compile(
            "(?ms)^[ \\t]*(?:```|~~~)[ \\t]*(?:triage[-_ ]?requests?|oc[-_ ]?requests?)[ \\t]*\\r?\\n(.*?)^[ \\t]*(?:```|~~~)");

    private EvidenceRequestParser() {
    }

    /** Every command asked for, each as the words after {@code oc}. Empty when the message asks for none. */
    public static List<List<String>> parse(String message) {
        List<List<String>> commands = new ArrayList<>();
        if (message == null) {
            return commands;
        }
        Matcher block = BLOCK.matcher(message);
        while (block.find()) {
            for (String line : block.group(1).split("\\r?\\n")) {
                List<String> words = commandLine(line);
                if (!words.isEmpty() && commands.size() < EvidenceRequest.MAX_COMMANDS && !commands.contains(words)) {
                    commands.add(words);
                }
            }
        }
        return commands;
    }

    /**
     * One line as the words after {@code oc}. Empty for a blank line, a comment, or anything that is
     * not an oc command. A leading {@code $} prompt is ignored.
     */
    public static List<String> commandLine(String line) {
        String text = line == null ? "" : line.strip();
        if (text.startsWith("$ ")) {
            text = text.substring(2).strip();
        }
        if (text.isEmpty() || text.startsWith("#")) {
            return List.of();
        }
        List<String> words = words(text);
        if (words.size() < 2 || !(words.get(0).equals("oc") || words.get(0).equals("kubectl"))) {
            return List.of();
        }
        return List.copyOf(words.subList(1, words.size()));
    }

    /**
     * Splits on spaces, keeping quoted text together, as a shell would for a plain command. Nothing
     * is expanded: a pipe or a redirect stays a word, and the read-only policy then refuses it.
     */
    static List<String> words(String text) {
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
