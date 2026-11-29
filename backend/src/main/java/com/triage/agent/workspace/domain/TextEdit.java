package com.triage.agent.workspace.domain;

/**
 * One change to the text of a file: a piece of it, copied exactly, and what takes its place.
 *
 * @param oldText what is there now
 * @param newText what it becomes
 * @param all     replace every occurrence; otherwise the piece must be there exactly once
 */
public record TextEdit(String oldText, String newText, boolean all) {

    /**
     * What a change did.
     *
     * @param text         the whole text after the change
     * @param replacements how many places changed
     * @param line         the line of the first place, counted from 1
     * @param before       the whole lines the first place stood on, as they were
     * @param after        those lines as they are now; empty when whole lines were taken out
     */
    public record Applied(String text, int replacements, int line, String before, String after) {
    }

    /**
     * @param file how the file is named in a message
     * @throws IllegalArgumentException with a sentence that tells a model what to do differently
     */
    public Applied applyTo(String text, String file) {
        if (oldText == null || oldText.isEmpty()) {
            throw new IllegalArgumentException("old_string is empty. Give the exact text to replace in " + file
                    + ", or use write_file to write the whole file.");
        }
        String from = oldText;
        String to = newText == null ? "" : newText;
        if (!text.contains(from) && text.contains("\r\n") && !from.contains("\r\n")) {
            // the file has Windows line ends and the model wrote plain ones
            from = from.replace("\n", "\r\n");
            to = to.replace("\r\n", "\n").replace("\n", "\r\n");
        }
        if (from.equals(to)) {
            throw new IllegalArgumentException("old_string and new_string are the same, so nothing would change in "
                    + file + ".");
        }
        int first = text.indexOf(from);
        if (first < 0) {
            throw new IllegalArgumentException("old_string was not found in " + file + ". " + nearMiss(text, from)
                    + "Read the file again with read_file and copy the text exactly, with its indentation and "
                    + "without the line numbers.");
        }
        int count = 0;
        for (int at = first; at >= 0; at = text.indexOf(from, at + from.length())) {
            count++;
        }
        if (count > 1 && !all) {
            throw new IllegalArgumentException("old_string occurs " + count + " times in " + file + ". Add the lines "
                    + "around it so that it is there only once, or set replace_all to true.");
        }
        String changed = all ? text.replace(from, to) : text.substring(0, first) + to + text.substring(first + from.length());
        int line = 1;
        for (int i = 0; i < first; i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        boolean wholeLinesGone = to.isEmpty() && from.endsWith("\n") && (first == 0 || text.charAt(first - 1) == '\n');
        return new Applied(changed, count, line, wholeLines(text, first, first + from.length()),
                wholeLinesGone ? "" : wholeLines(changed, first, first + to.length()));
    }

    /** The lines that hold the characters from {@code start} to {@code end}, without the last line's end. */
    private static String wholeLines(String text, int start, int end) {
        int from = text.lastIndexOf('\n', start - 1) + 1;
        // a piece that ends with its line does not reach into the next one
        int last = end > start && text.charAt(end - 1) == '\n' ? end - 1 : end;
        int to = text.indexOf('\n', last);
        return text.substring(from, to < 0 ? text.length() : to);
    }

    /** A hint when the text is there apart from its spaces, which is the usual reason for a miss. */
    private static String nearMiss(String text, String wanted) {
        String firstLine = wanted.strip().lines().findFirst().orElse("").strip();
        if (firstLine.length() < 4) {
            return "";
        }
        int number = 0;
        for (String line : text.lines().toList()) {
            number++;
            if (line.strip().equals(firstLine)) {
                return "Its first line is at line " + number + ", so the indentation or a later line differs. ";
            }
        }
        return "";
    }
}
