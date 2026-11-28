package com.triage.agent.bridge.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The answer contract every agent must return: a diagnosis and how sure it is (0 to 100).
 * Parsing is forgiving about what surrounds the JSON (code fences, a sentence before or after)
 * and strict about the fields themselves.
 */
public record StructuredAnswer(String diagnosis, int confidence) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The instruction appended to a prompt when a structured answer is wanted. */
    public static final String INSTRUCTION = """
            Reply with a single JSON object and nothing else, in exactly this shape:
            {"diagnosis": "<one or two sentences>", "confidence": <integer from 0 to 100>}
            Do not wrap the JSON in code fences.""";

    /** @throws IllegalArgumentException with a message a person can act on */
    public static StructuredAnswer parse(String reply) {
        if (reply == null || reply.isBlank()) {
            throw new IllegalArgumentException("The reply was empty.");
        }
        int start = reply.indexOf('{');
        int end = reply.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("The reply contained no JSON object.");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(reply.substring(start, end + 1));
        } catch (Exception e) {
            throw new IllegalArgumentException("The reply was not valid JSON.");
        }
        JsonNode diagnosis = node.get("diagnosis");
        if (diagnosis == null || !diagnosis.isTextual() || diagnosis.asText().isBlank()) {
            throw new IllegalArgumentException("The JSON has no \"diagnosis\" text.");
        }
        JsonNode confidence = node.get("confidence");
        if (confidence == null || !confidence.isNumber()) {
            throw new IllegalArgumentException("The JSON has no numeric \"confidence\".");
        }
        double value = confidence.asDouble();
        if (value < 0 || value > 100) {
            throw new IllegalArgumentException("\"confidence\" must be between 0 and 100, got " + confidence.asText() + ".");
        }
        return new StructuredAnswer(diagnosis.asText().trim(), (int) Math.round(value));
    }
}
