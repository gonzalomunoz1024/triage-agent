package com.triage.agent.bridge.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Builds the messages of a conversation from the events of its runs, and cuts a long conversation
 * down to what a model can take.
 *
 * <p>Not thread safe: one run feeds it at a time, in event order.
 */
public final class Transcript {

    /** Stands in for the output of a call that never finished, so every call keeps its answer. */
    public static final String NOT_RUN = "Not run: the session was stopped before this finished.";

    static final int KEEP_RECENT = 6;
    static final int SHORTENED_RESULT_CHARS = 1_200;
    static final String DROPPED = "[This older output was dropped to save space. Run the command again if you need it.]";
    static final int FLAT_RESULT_CHARS = 2_000;

    private final List<Message> messages = new ArrayList<>();
    private final StringBuilder text = new StringBuilder();
    private final List<Message.Call> calls = new ArrayList<>();
    private final List<Message.Result> results = new ArrayList<>();

    public Transcript() {
    }

    public Transcript(List<Message> earlier) {
        messages.addAll(earlier);
    }

    /** Something the person, or the app on their behalf, said to the model. */
    public void user(String said) {
        user(said, List.of());
    }

    /** Something the person said to the model, with the pictures they attached to it. */
    public void user(String said, List<ImageRef> images) {
        close();
        messages.add(Message.user(said, images));
    }

    /** Takes in one event of a run. Events that are not part of what the model said are ignored. */
    public void accept(PromptEvent event) {
        if (event instanceof PromptEvent.Chunk chunk) {
            if (!results.isEmpty()) {
                round();
            }
            text.append(chunk.text());
        } else if (event instanceof PromptEvent.ToolCall call) {
            // a call that arrives after a result opens the model's next reply
            if (!results.isEmpty()) {
                round();
            }
            calls.add(new Message.Call(call.callId(), call.name(), call.input()));
        } else if (event instanceof PromptEvent.ToolResult result) {
            results.add(new Message.Result(result.callId(), result.name(), result.output()));
        }
    }

    /** Ends what the model was saying. A call left without a result gets {@link #NOT_RUN}. */
    public void close() {
        round();
    }

    /** Everything said so far, oldest first. Call {@link #close()} first when a run has just ended. */
    public List<Message> messages() {
        return List.copyOf(messages);
    }

    /**
     * Forgets everything after the first {@code size} messages, for something that was said and
     * turned out not to belong in the conversation.
     */
    public void rewind(int size) {
        close();
        while (messages.size() > Math.max(0, size)) {
            messages.remove(messages.size() - 1);
        }
    }

    private void round() {
        if (text.isEmpty() && calls.isEmpty()) {
            results.clear();
            return;
        }
        messages.add(Message.assistant(text.toString(), calls));
        if (!calls.isEmpty()) {
            Map<String, Message.Result> byCall = results.stream()
                    .collect(Collectors.toMap(Message.Result::callId, result -> result, (first, second) -> first));
            messages.add(Message.results(calls.stream()
                    .map(call -> byCall.getOrDefault(call.callId(), new Message.Result(call.callId(), call.name(), NOT_RUN)))
                    .toList()));
        }
        text.setLength(0);
        calls.clear();
        results.clear();
    }

    public static int size(List<Message> messages) {
        return messages.stream().mapToInt(Message::size).sum();
    }

    /**
     * The same conversation in at most {@code budget} characters, as far as that can be done
     * without losing what the person said. Old tool output goes first: shortened, then dropped.
     * After that older pictures are left out, then the oldest rounds of tool use. The first message, what
     * the person said and the last few messages are kept whole.
     */
    public static List<Message> fit(List<Message> messages, int budget) {
        List<Message> fitted = new ArrayList<>(messages);
        int old = Math.max(0, fitted.size() - KEEP_RECENT);
        for (int pass = 0; pass < 2 && size(fitted) > budget; pass++) {
            for (int i = 0; i < old && size(fitted) > budget; i++) {
                Message message = fitted.get(i);
                if (message.results().isEmpty()) {
                    continue;
                }
                boolean drop = pass == 1;
                fitted.set(i, Message.results(message.results().stream()
                        .map(result -> new Message.Result(result.callId(), result.name(),
                                drop ? DROPPED : shorten(result.content(), SHORTENED_RESULT_CHARS)))
                        .toList()));
            }
        }
        // then the pictures of older messages: what was said about them stays, and so do their paths
        for (int i = 0; i < old && size(fitted) > budget; i++) {
            fitted.set(i, fitted.get(i).withoutImages());
        }
        // still too long: leave out whole rounds, oldest first, never the opening message
        int index = 1;
        while (size(fitted) > budget && index < fitted.size() - KEEP_RECENT) {
            Message message = fitted.get(index);
            if (message.fromUser()) {
                index++;
                continue;
            }
            fitted.remove(index);
            if (!message.calls().isEmpty() && index < fitted.size() && !fitted.get(index).results().isEmpty()) {
                fitted.remove(index);
            }
        }
        return List.copyOf(fitted);
    }

    /**
     * The conversation as plain text, for an agent that can only be sent one prompt. Tool use is
     * written as notes about what happened, so it cannot be mistaken for something to type.
     */
    public static String flatten(List<Message> messages) {
        StringBuilder flat = new StringBuilder();
        Map<String, String> outputs = messages.stream().flatMap(message -> message.results().stream())
                .collect(Collectors.toMap(Message.Result::callId, Message.Result::content, (first, second) -> first));
        for (Message message : messages) {
            if (message.fromUser()) {
                flat.append("[The user said]\n").append(message.text().strip()).append("\n\n");
            } else if (Message.ASSISTANT.equals(message.role())) {
                if (!message.text().isBlank()) {
                    flat.append("[You said]\n").append(message.text().strip()).append("\n\n");
                }
                for (Message.Call call : message.calls()) {
                    flat.append("[You called the tool ").append(call.name()).append(" with ").append(call.input())
                            .append(". It returned]\n")
                            .append(shorten(outputs.getOrDefault(call.callId(), NOT_RUN).strip(), FLAT_RESULT_CHARS))
                            .append("\n\n");
                }
            }
        }
        return flat.toString().strip();
    }

    static String shorten(String content, int limit) {
        if (content.length() <= limit) {
            return content;
        }
        return content.substring(0, limit) + "\n[… " + (content.length() - limit)
                + " more characters of this older output were cut to save space]";
    }
}
