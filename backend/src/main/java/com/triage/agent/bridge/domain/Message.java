package com.triage.agent.bridge.domain;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One message of a conversation, in the shape a chat model reads it. An assistant message may
 * carry tool calls; the user message right after it then carries their results, one per call.
 *
 * @param role    {@link #USER} or {@link #ASSISTANT}
 * @param text    what was said; empty for a message that only carries calls or results
 * @param calls   the tools the assistant asked for in this message
 * @param results what those tools returned, on the user message that follows
 * @param images  the pictures the person attached to this message, as files on this machine
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record Message(String role, String text, List<Call> calls, List<Result> results, List<ImageRef> images) {

    public static final String USER = "user";
    public static final String ASSISTANT = "assistant";
    /** What one picture is counted as against a model's input, in characters. A guess on the safe side. */
    static final int IMAGE_CHARS = 6_000;

    public record Call(String callId, String name, Map<String, Object> input) {

        public Call {
            input = input == null ? Map.of() : input;
        }
    }

    public record Result(String callId, String name, String content) {

        public Result {
            content = content == null ? "" : content;
        }
    }

    public Message {
        text = text == null ? "" : text;
        calls = calls == null ? List.of() : List.copyOf(calls);
        results = results == null ? List.of() : List.copyOf(results);
        // a conversation kept before pictures could be attached has none
        images = images == null ? List.of() : List.copyOf(images);
    }

    public Message(String role, String text, List<Call> calls, List<Result> results) {
        this(role, text, calls, results, List.of());
    }

    public static Message user(String text) {
        return new Message(USER, text, List.of(), List.of());
    }

    /** What the person said, with the pictures they attached to it. */
    public static Message user(String text, List<ImageRef> images) {
        return new Message(USER, text, List.of(), List.of(), images);
    }

    /** The same message with its pictures left out; what it says still names them. */
    public Message withoutImages() {
        return images.isEmpty() ? this : new Message(role, text, calls, results, List.of());
    }

    public static Message assistant(String text, List<Call> calls) {
        return new Message(ASSISTANT, text, calls, List.of());
    }

    /** The answer to an assistant message's tool calls. */
    public static Message results(List<Result> results) {
        return new Message(USER, "", List.of(), results);
    }

    @JsonIgnore
    public boolean fromUser() {
        return USER.equals(role) && results.isEmpty();
    }

    /** Roughly how much of a model's input this message takes, in characters. */
    @JsonIgnore
    public int size() {
        int size = text.length();
        for (Call call : calls) {
            size += call.name().length() + String.valueOf(call.input()).length() + 20;
        }
        for (Result result : results) {
            size += result.content().length() + 20;
        }
        return size + images.size() * IMAGE_CHARS;
    }
}
