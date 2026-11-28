package com.triage.agent.bridge.adapters.outbound;

import java.util.List;
import java.util.Map;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.triage.agent.bridge.domain.Findings;
import com.triage.agent.bridge.domain.Plan;
import com.triage.agent.bridge.domain.ToolDefinition;
import com.triage.agent.bridge.domain.ToolOutput;
import com.triage.agent.bridge.ports.outbound.ToolbeltPort;

import reactor.core.publisher.Mono;

/**
 * The tools that let an agent talk to the person in a structured way: {@code update_plan} to show
 * what it intends to do and how far it is, {@code ask_user} when only the person can tell it
 * something, and {@code report_findings} when it has a conclusion. The last two are what turns a
 * chat reply into a triage: a run that ends without either is not finished.
 *
 * <p>The use case that runs a prompt intercepts these calls, because showing a plan, a question or
 * a report to the person, and waiting for an answer, needs the run they belong to. What is here is
 * what the model is told about them, the check of a plan and of a report, and what happens when
 * nobody intercepts.
 */
@Component
@Order(0)
public class SessionToolbeltAdapter implements ToolbeltPort {

    public static final String ID = "session";
    public static final String ASK_USER = "ask_user";
    public static final String REPORT_FINDINGS = "report_findings";
    public static final String UPDATE_PLAN = "update_plan";

    public static final String PLANNED_TEXT = "The user sees the plan. Carry on with the step that is in progress; "
            + "do not wait for them.";

    public static final String REPORTED_TEXT = "Recorded and shown to the user as a report. Now write two or three "
            + "sentences for them: what you found and what they should do next. Do not repeat the report.";
    public static final String NOBODY_TO_ASK_TEXT = "The user cannot be asked right now. Say what you assumed and "
            + "carry on, or finish with what you have.";

    private static final ToolDefinition ASK = new ToolDefinition(
            ASK_USER,
            "Asks the user one question and waits for their answer, which is returned to you. Use it when you are "
                    + "blocked on something only they can know: which environment or cluster, when it started, how "
                    + "to reproduce it, what they already tried, or which of two readings of their request they "
                    + "mean. Do not ask for what you can find out with the other tools. One question per call.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "question", Map.of("type", "string", "description", "The question, in one or two sentences."),
                            "options", Map.of(
                                    "type", "array",
                                    "items", Map.of("type", "string"),
                                    "description", "Two to four short answers to offer as buttons, when the answer is "
                                            + "a choice. The user can still type something else."),
                            "why", Map.of("type", "string", "description", "One sentence on what the answer unblocks.")),
                    "required", List.of("question")));

    private static final ToolDefinition PLAN = new ToolDefinition(
            UPDATE_PLAN,
            "Shows the user your plan as a checklist and keeps it up to date, so they can follow a long "
                    + "investigation. Call it when you know the steps (three to seven, a few words each), and again "
                    + "whenever a step is finished or the plan changes. Always send the whole list. Put it in the same "
                    + "reply as the next tool you call, so it costs no extra turn. It returns at once: the user is "
                    + "not asked anything.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "steps", Map.of(
                                    "type", "array",
                                    "description", "Every step of the plan, in the order you will do them.",
                                    "items", Map.of(
                                            "type", "object",
                                            "properties", Map.of(
                                                    "step", Map.of("type", "string",
                                                            "description", "What you will do, in a few words."),
                                                    "status", Map.of("type", "string",
                                                            "enum", List.of(Plan.PENDING, Plan.IN_PROGRESS, Plan.DONE, Plan.SKIPPED),
                                                            "description", "Keep exactly one step in_progress while "
                                                                    + "you work. skipped is for a step that turned "
                                                                    + "out not to be needed.")),
                                            "required", List.of("step", "status")))),
                    "required", List.of("steps")));

    private static final ToolDefinition REPORT = new ToolDefinition(
            REPORT_FINDINGS,
            "Reports the conclusion of an investigation to the user as a structured report. Call it once, when you "
                    + "can name the cause, or when you have run out of things to check and must say how far you got. "
                    + "Take every file, line and quote from what you actually read with the other tools.",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "summary", Map.of("type", "string", "description", "What is wrong, in one or two sentences."),
                            "rootCause", Map.of("type", "string",
                                    "description", "Why it happens, as specifically as the evidence allows."),
                            "locations", Map.of(
                                    "type", "array",
                                    "description", "Where the cause is, most important first.",
                                    "items", Map.of(
                                            "type", "object",
                                            "properties", Map.of(
                                                    "file", Map.of("type", "string",
                                                            "description", "Path starting with the repository folder, "
                                                                    + "for example checkout/src/main/java/App.java"),
                                                    "line", Map.of("type", "integer", "description", "1-based line number"),
                                                    "note", Map.of("type", "string",
                                                            "description", "What is wrong at this place")),
                                            "required", List.of("file"))),
                            "evidence", Map.of(
                                    "type", "array",
                                    "items", Map.of("type", "string"),
                                    "description", "The lines of code, log excerpts or command results the conclusion "
                                            + "rests on, quoted."),
                            "fix", Map.of("type", "string", "description", "What to change. Leave out when you have none."),
                            "confidence", Map.of("type", "integer", "minimum", 0, "maximum", 100,
                                    "description", "How sure you are of the root cause: 90 and up only when you saw "
                                            + "it fail or the code leaves no other reading."),
                            "notChecked", Map.of(
                                    "type", "array",
                                    "items", Map.of("type", "string"),
                                    "description", "What you could not verify, and what would settle it.")),
                    "required", List.of("summary", "rootCause", "confidence")));

    static final String METHOD = """
            How to work on a problem the user wants triaged:
            - Investigate before you answer. Read the evidence (logs, events, recent commits, the code), form a \
            theory, then check it against the code or the cluster. Keep going until you can point at the cause.
            - Never end a reply by saying what you will look at next. If there is more to check, call the next \
            tool in the same reply.
            - When the work will take more than two or three tool calls, show the user your plan with \
            update_plan in the same reply as your first tool call, and send it again as steps are finished. \
            Before report_findings, send it one last time with every step done or skipped.
            - When you can name the cause, call report_findings once, then write a short closing message. Give \
            code locations as path:line, taken from what you read (grep -n, or the numbered lines of a file), \
            never from memory.
            - When something only the user can know is in the way, call ask_user with one specific question \
            instead of guessing. Do not ask for what you can find out yourself.
            - If you run out of things to check, still call report_findings: say how far you got, with a low \
            confidence and what would settle it.
            - A greeting or a plain question needs none of this: just answer it.""";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String label() {
        return "Plan, questions and findings";
    }

    @Override
    public String description() {
        return "The model shows you its plan and ticks the steps off as it goes, can ask you a question and wait for "
                + "your answer, and ends an investigation with a report: root cause, file and line, evidence, fix "
                + "and confidence.";
    }

    @Override
    public List<ToolDefinition> tools() {
        return List.of(PLAN, ASK, REPORT);
    }

    @Override
    public Mono<String> instructions() {
        return Mono.just(METHOD);
    }

    @Override
    public int maxToolRounds() {
        return 4;
    }

    @Override
    public Mono<ToolOutput> call(String name, Map<String, Object> input) {
        return Mono.fromSupplier(() -> switch (name) {
            case REPORT_FINDINGS -> {
                try {
                    Findings.from(input);
                    yield ToolOutput.ok(REPORTED_TEXT);
                } catch (IllegalArgumentException e) {
                    yield ToolOutput.failed(e.getMessage() + " Call report_findings again with it.");
                }
            }
            case UPDATE_PLAN -> {
                try {
                    Plan.from(input);
                    yield ToolOutput.ok(PLANNED_TEXT);
                } catch (IllegalArgumentException e) {
                    yield ToolOutput.failed(e.getMessage() + " Call update_plan again with them.");
                }
            }
            case ASK_USER -> ToolOutput.failed(NOBODY_TO_ASK_TEXT);
            default -> throw new IllegalArgumentException("Unknown tool: " + name);
        });
    }
}
