package com.triage.agent.bridge.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class TranscriptTest {

    private static PromptEvent.ToolCall call(String id, String name) {
        return new PromptEvent.ToolCall(id, name, Map.of("q", id));
    }

    private static PromptEvent.ToolResult result(String id, String name, String output) {
        return new PromptEvent.ToolResult(id, name, output, ToolOutput.OK);
    }

    @Test
    void aPlainAnswerIsOneAssistantMessage() {
        Transcript transcript = new Transcript();
        transcript.user("hello");
        transcript.accept(new PromptEvent.Chunk("Hi "));
        transcript.accept(new PromptEvent.Chunk("there."));
        transcript.accept(new PromptEvent.Done("m", 0, 5L));
        transcript.close();

        assertThat(transcript.messages()).containsExactly(Message.user("hello"), Message.assistant("Hi there.", List.of()));
    }

    @Test
    void everyRoundOfToolUseIsACallMessageAndItsResults() {
        Transcript transcript = new Transcript();
        transcript.user("why is it down?");
        transcript.accept(new PromptEvent.Chunk("Let me look."));
        transcript.accept(call("c1", "run_oc"));
        transcript.accept(new PromptEvent.ApprovalRequested("c1", ToolRisk.ASK, "because"));
        transcript.accept(result("c1", "run_oc", "pods"));
        transcript.accept(call("c2", "grep"));
        transcript.accept(result("c2", "grep", "lines"));
        transcript.accept(new PromptEvent.Chunk("It is the probe."));
        transcript.close();

        List<Message> messages = transcript.messages();
        assertThat(messages).hasSize(6);
        assertThat(messages.get(1).text()).isEqualTo("Let me look.");
        assertThat(messages.get(1).calls()).extracting(Message.Call::callId).containsExactly("c1");
        assertThat(messages.get(2).results()).extracting(Message.Result::content).containsExactly("pods");
        assertThat(messages.get(2).role()).isEqualTo(Message.USER);
        assertThat(messages.get(2).fromUser()).isFalse();
        assertThat(messages.get(3).calls()).extracting(Message.Call::name).containsExactly("grep");
        assertThat(messages.get(4).results()).extracting(Message.Result::callId).containsExactly("c2");
        assertThat(messages.get(5)).isEqualTo(Message.assistant("It is the probe.", List.of()));
    }

    @Test
    void callsMadeTogetherShareOneMessageAndKeepTheirOrder() {
        Transcript transcript = new Transcript();
        transcript.user("go");
        transcript.accept(call("c1", "a"));
        transcript.accept(call("c2", "b"));
        transcript.accept(result("c2", "b", "second"));
        transcript.accept(result("c1", "a", "first"));
        transcript.close();

        List<Message> messages = transcript.messages();
        assertThat(messages.get(1).calls()).extracting(Message.Call::callId).containsExactly("c1", "c2");
        assertThat(messages.get(2).results()).extracting(Message.Result::content).containsExactly("first", "second");
    }

    @Test
    void aCallThatNeverFinishedStillGetsAnAnswer() {
        Transcript transcript = new Transcript();
        transcript.user("go");
        transcript.accept(call("c1", "slow"));
        transcript.user("actually, stop and look at the other repo");

        List<Message> messages = transcript.messages();
        assertThat(messages).hasSize(4);
        assertThat(messages.get(2).results()).extracting(Message.Result::content).containsExactly(Transcript.NOT_RUN);
        assertThat(messages.get(3).fromUser()).isTrue();
    }

    @Test
    void aConversationThatFitsIsLeftAlone() {
        List<Message> messages = List.of(Message.user("a"), Message.assistant("b", List.of()));
        assertThat(Transcript.fit(messages, 1_000)).isEqualTo(messages);
    }

    @Test
    void oldToolOutputIsShortenedFirstAndRecentOutputIsKept() {
        List<Message> messages = conversation(8, 5_000);
        int budget = Transcript.size(messages) - 10_000;

        List<Message> fitted = Transcript.fit(messages, budget);

        assertThat(Transcript.size(fitted)).isLessThanOrEqualTo(budget);
        assertThat(fitted).hasSameSizeAs(messages);
        assertThat(fitted.get(0)).isEqualTo(messages.get(0));
        assertThat(fitted.get(2).results().get(0).content()).contains("were cut to save space").hasSizeLessThan(1_400);
        // the last rounds are what the model is working from
        assertThat(fitted.subList(fitted.size() - Transcript.KEEP_RECENT, fitted.size()))
                .isEqualTo(messages.subList(messages.size() - Transcript.KEEP_RECENT, messages.size()));
    }

    @Test
    void whenShorteningIsNotEnoughOldOutputIsDroppedAndThenOldRounds() {
        List<Message> messages = conversation(12, 5_000);

        List<Message> dropped = Transcript.fit(messages, 30_000);
        assertThat(Transcript.size(dropped)).isLessThanOrEqualTo(30_000);
        assertThat(dropped.get(2).results().get(0).content()).isEqualTo(Transcript.DROPPED);

        List<Message> shortest = Transcript.fit(messages, 16_000);
        assertThat(shortest.size()).isLessThan(messages.size());
        assertThat(shortest.get(0)).isEqualTo(messages.get(0));
        // every call that is left still has its results right after it
        for (int i = 0; i < shortest.size(); i++) {
            if (!shortest.get(i).calls().isEmpty()) {
                assertThat(shortest.get(i + 1).results()).extracting(Message.Result::callId)
                        .containsExactlyElementsOf(shortest.get(i).calls().stream().map(Message.Call::callId).toList());
            }
        }
    }

    @Test
    void whatThePersonSaidIsNeverLeftOut() {
        List<Message> messages = new ArrayList<>(conversation(6, 5_000));
        messages.add(3, Message.user("also check the payments namespace"));
        messages.addAll(conversation(6, 5_000).subList(1, 13));

        List<Message> fitted = Transcript.fit(messages, 12_000);

        assertThat(fitted).contains(Message.user("also check the payments namespace"));
    }

    @Test
    void aPictureCountsAgainstTheBudgetAndOlderPicturesGoBeforeWhatWasSaid() {
        ImageRef login = new ImageRef("/home/me/triage-workspace/uploads/login.png", "image/png", "uploads/login.png");
        ImageRef latest = new ImageRef("/home/me/triage-workspace/uploads/latest.png", "image/png", "uploads/latest.png");
        List<Message> messages = new ArrayList<>();
        messages.add(Message.user("why does login fail? [Attached pictures] - uploads/login.png", List.of(login)));
        for (int round = 0; round < 6; round++) {
            messages.add(Message.assistant("answer " + round, List.of()));
            messages.add(Message.user("question " + round));
        }
        messages.add(Message.user("and this one? - uploads/latest.png", List.of(latest)));

        assertThat(Message.user("hello", List.of(login)).size()).isEqualTo(5 + Message.IMAGE_CHARS);
        // room for everything: nothing is touched
        assertThat(Transcript.fit(messages, 50_000)).isEqualTo(messages);

        List<Message> fitted = Transcript.fit(messages, Message.IMAGE_CHARS + 500);
        // the old picture is no longer shown, what was said about it still is, and the new one stays
        assertThat(fitted.get(0).images()).isEmpty();
        assertThat(fitted.get(0).text()).contains("uploads/login.png");
        assertThat(fitted.get(fitted.size() - 1).images()).containsExactly(latest);
        assertThat(fitted).hasSameSizeAs(messages);
    }

    @Test
    void theFlatFormReadsAsNotesAndCutsLongOutput() {
        Transcript transcript = new Transcript();
        transcript.user("why is it down?");
        transcript.accept(new PromptEvent.Chunk("Looking."));
        transcript.accept(call("c1", "run_oc"));
        transcript.accept(result("c1", "run_oc", "x".repeat(5_000)));
        transcript.accept(new PromptEvent.Chunk("The probe fails."));
        transcript.close();

        String flat = Transcript.flatten(transcript.messages());

        assertThat(flat).startsWith("[The user said]\nwhy is it down?")
                .contains("[You said]\nLooking.")
                .contains("[You called the tool run_oc with {q=c1}. It returned]")
                .contains("more characters of this older output were cut")
                .endsWith("[You said]\nThe probe fails.");
        assertThat(flat.length()).isLessThan(3_000);
    }

    /** A first message, then {@code rounds} rounds of one call with {@code outputChars} of output each. */
    private static List<Message> conversation(int rounds, int outputChars) {
        Transcript transcript = new Transcript();
        transcript.user("triage this");
        for (int i = 0; i < rounds; i++) {
            transcript.accept(new PromptEvent.Chunk("step " + i));
            transcript.accept(call("c" + i, "run"));
            transcript.accept(result("c" + i, "run", String.valueOf(i).repeat(outputChars)));
        }
        transcript.close();
        return transcript.messages();
    }
}
