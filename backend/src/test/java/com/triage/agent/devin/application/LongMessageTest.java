package com.triage.agent.devin.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

class LongMessageTest {

    private static final Pattern MARKS = Pattern.compile(
            "\\[Part \\d+ of \\d+, continuing the message before this one\\.]\\n\\n"
                    + "|\\n\\n\\[Part \\d+ of \\d+\\. This message continues in the next one: wait for part \\d+ "
                    + "before you act on it\\.]");

    private static String lines(int count) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < count; i++) {
            text.append("2026-01-01T10:00:00Z INFO request ").append(i).append(" handled in 12 ms\n");
        }
        return text.toString().strip();
    }

    @Test
    void aMessageThatFitsIsSentAsItIs() {
        assertThat(LongMessage.split("short", 30_000)).containsExactly("short");
        String exactly = "x".repeat(25_000);
        assertThat(LongMessage.split(exactly, 25_000)).containsExactly(exactly);
    }

    @Test
    void aLongMessageGoesInPartsThatEachFitAndLoseNothing() {
        String text = "Here is what the log says.\n\n" + lines(2_000);
        assertThat(text.length()).isGreaterThan(100_000);

        List<String> parts = LongMessage.split(text, 25_000);

        assertThat(parts).hasSizeGreaterThan(4).allSatisfy(part -> assertThat(part.length())
                .isLessThanOrEqualTo(25_000));
        // parts are filled, not cut short
        assertThat(parts.subList(0, parts.size() - 1)).allSatisfy(part -> assertThat(part.length())
                .isGreaterThan(24_000));
        // every part says where it stands; all but the last ask Devin to wait for the rest
        int count = parts.size();
        assertThat(parts.get(0)).startsWith("Here is what the log says.")
                .endsWith("[Part 1 of " + count + ". This message continues in the next one: wait for part " + count
                        + " before you act on it.]");
        assertThat(parts.get(1)).startsWith("[Part 2 of " + count + ", continuing the message before this one.]");
        assertThat(parts.get(count - 1)).startsWith("[Part " + count + " of " + count + ", continuing")
                .endsWith("request 1999 handled in 12 ms").doesNotContain("wait for part");
        // parts end at the end of a line, and put together they are the message again
        String together = String.join("\n", parts.stream().map(part -> MARKS.matcher(part).replaceAll("")).toList());
        assertThat(together).isEqualTo(text);
    }

    @Test
    void aFencedBlockThatIsCutIsClosedAndOpenedAgain() {
        String text = "### pods.txt: the pods\n~~~~\n" + lines(600) + "\n~~~~\n\nAsk with a block:\n```triage-request\n"
                + "oc get pods\n```\nEND";

        List<String> parts = LongMessage.split(text, 8_000);

        assertThat(parts).hasSizeGreaterThan(2).allSatisfy(part -> assertThat(part.length())
                .isLessThanOrEqualTo(8_000));
        for (String part : parts) {
            // in every part each fence that opens also closes
            assertThat(part.lines().filter(line -> line.equals("~~~~")).count() % 2).isZero();
            assertThat(part.lines().filter(line -> line.startsWith("```")).count() % 2).isZero();
        }
        assertThat(parts.get(1).lines().skip(2).findFirst()).hasValue("~~~~");
        assertThat(parts.get(parts.size() - 1)).contains("```triage-request\noc get pods\n```").endsWith("END");
        // no line of the output is lost or doubled
        long lines = parts.stream().flatMap(String::lines).filter(line -> line.contains(" INFO request ")).count();
        assertThat(lines).isEqualTo(600);
    }

    @Test
    void aLineLongerThanAPartIsCut() {
        String text = "start " + "x".repeat(70_000) + " end";

        List<String> parts = LongMessage.split(text, 30_000);

        assertThat(parts).hasSize(3).allSatisfy(part -> assertThat(part.length()).isLessThanOrEqualTo(30_000));
        assertThat(String.join("", parts.stream().map(part -> MARKS.matcher(part).replaceAll("")).toList()))
                .isEqualTo(text);
    }

    @Test
    void evenAVerySmallLimitIsKept() {
        List<String> parts = LongMessage.split(lines(200), MessageSizes.FLOOR);

        assertThat(parts).allSatisfy(part -> assertThat(part.length()).isLessThanOrEqualTo(MessageSizes.FLOOR));
    }
}
