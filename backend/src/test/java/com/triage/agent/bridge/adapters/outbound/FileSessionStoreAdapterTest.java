package com.triage.agent.bridge.adapters.outbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.triage.agent.bridge.domain.Findings;
import com.triage.agent.bridge.domain.ImageRef;
import com.triage.agent.bridge.domain.Message;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.SavedImage;
import com.triage.agent.bridge.domain.SavedSession;
import com.triage.agent.bridge.domain.SavedTurn;
import com.triage.agent.bridge.domain.SessionSummary;

class FileSessionStoreAdapterTest {

    private static final String ID = "0b0f7a4e-52a0-4b6e-9a57-6d3c1f0f2a11";
    private static final String OTHER = "7c1d2e3f-0000-4000-8000-123456789abc";
    private static final Instant THEN = Instant.parse("2026-11-28T10:00:00Z");

    @TempDir
    Path home;
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private FileSessionStoreAdapter store;

    @BeforeEach
    void setUp() {
        store = new FileSessionStoreAdapter(home.toString(), true, mapper);
    }

    @Test
    void whatIsSavedComesBackAsItWas() {
        SavedSession session = session(ID, "Why is checkout failing?", THEN);
        store.save(session);

        assertThat(store.load(ID)).contains(session);
        // every kind of event the page is shown survives the trip
        assertThat(store.load(ID).orElseThrow().turns().get(0).events()).extracting(event -> event.getClass().getSimpleName())
                .containsExactly("Chunk", "ToolCall", "ApprovalRequested", "ApprovalResolved", "ToolResult", "Question",
                        "Answered", "Nudged", "Reported", "Parsed", "ParseError", "Done");
    }

    @Test
    void theFileIsReadableOnlyByItsOwner() throws IOException {
        store.save(session(ID, "hello", THEN));

        Path file = home.resolve("sessions").resolve(ID + ".json");
        assertThat(file).isRegularFile();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent()))).isEqualTo("rwx------");
        // nothing half-written is left next to it
        try (var files = Files.list(file.getParent())) {
            assertThat(files).containsExactly(file);
        }
        assertThat(store.place()).isEqualTo(file.getParent().toString());
    }

    @Test
    void theListReadsTheSummaryAndNotTheWholeFile() throws IOException {
        store.save(session(ID, "the first", THEN));
        store.save(session(OTHER, "the second", THEN.plusSeconds(60)));

        assertThat(store.list()).extracting(SessionSummary::title).containsExactlyInAnyOrder("the first", "the second");

        // a file cut off after its summary still lists, which only works when nothing after it is read
        Path file = home.resolve("sessions").resolve(ID + ".json");
        String whole = Files.readString(file);
        Files.writeString(file, whole.substring(0, whole.indexOf("\"transcript\"")));
        assertThat(store.list()).extracting(SessionSummary::title).containsExactlyInAnyOrder("the first", "the second");
        // though it can no longer be opened
        assertThat(store.load(ID)).isEmpty();
    }

    @Test
    void aSaveReplacesWhatWasThereAndTheListFollows() {
        store.save(session(ID, "before", THEN));
        assertThat(store.list()).extracting(SessionSummary::title).containsExactly("before");

        store.save(session(ID, "after, and a good deal longer than it was", THEN.plusSeconds(5)));
        assertThat(store.list()).extracting(SessionSummary::title).containsExactly("after, and a good deal longer than it was");
        assertThat(store.load(ID).orElseThrow().summary().updated()).isEqualTo(THEN.plusSeconds(5));
    }

    @Test
    void filesThatAreNotSessionsAreLeftOutAndLeftAlone() throws IOException {
        store.save(session(ID, "a real one", THEN));
        Path folder = home.resolve("sessions");
        Files.writeString(folder.resolve("notes.json"), "{\"summary\":{\"id\":\"notes\"}}");
        Files.writeString(folder.resolve(OTHER + ".json"), "this is not json");
        // a file under another session's name does not pass for that session
        Files.writeString(folder.resolve("aaaaaaaa-0000-4000-8000-000000000000.json"), mapper.writeValueAsString(session(ID, "x", THEN)));

        assertThat(store.list()).extracting(SessionSummary::title).containsExactly("a real one");
        assertThat(store.load(OTHER)).isEmpty();
        assertThat(store.load("aaaaaaaa-0000-4000-8000-000000000000")).isEmpty();
        assertThat(folder.resolve("notes.json")).exists();
    }

    @Test
    void anIdThatIsNotOneOfOursNeverBecomesAPath() throws IOException {
        Path outside = home.resolve("outside.json");
        Files.writeString(outside, mapper.writeValueAsString(session("../outside", "x", THEN)));

        assertThat(store.load("../outside")).isEmpty();
        assertThat(store.load(null)).isEmpty();
        assertThat(store.delete("../outside")).isFalse();
        assertThat(outside).exists();
        assertThatThrownBy(() -> store.save(session("../outside", "x", THEN))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deletingRemovesTheFileAndSaysWhetherThereWasOne() {
        store.save(session(ID, "hello", THEN));

        assertThat(store.delete(ID)).isTrue();
        assertThat(store.load(ID)).isEmpty();
        assertThat(store.list()).isEmpty();
        assertThat(store.delete(ID)).isFalse();
    }

    @Test
    void picturesAttachedToAPromptAreKeptWithIt() {
        SavedSession plain = session(ID, "Why does login fail?", THEN);
        SavedTurn turn = plain.turns().get(0);
        SavedTurn withPicture = new SavedTurn(turn.id(), turn.prompt(), turn.skills(),
                List.of(new SavedImage("Login Error.png", "uploads/login-error.png", "image/png", 2048)), turn.agent(),
                turn.agentLabel(), turn.modelId(), turn.structured(), turn.autoRun(), turn.testMode(), turn.started(),
                turn.events(), turn.times());
        List<Message> transcript = new java.util.ArrayList<>(plain.transcript());
        transcript.set(0, Message.user("Why does login fail?", List.of(
                new ImageRef("/home/me/triage-workspace/uploads/login-error.png", "image/png", "uploads/login-error.png"))));
        SavedSession session = new SavedSession(SavedSession.VERSION, plain.summary(), plain.sessionAgent(),
                plain.agentSession(), transcript, List.of(withPicture));
        store.save(session);

        assertThat(store.load(ID)).contains(session);
    }

    @Test
    void aSessionKeptBeforePicturesCouldBeAttachedStillOpens() throws IOException {
        SavedSession session = session(ID, "hello", THEN);
        store.save(session);
        Path file = home.resolve("sessions").resolve(ID + ".json");
        String whole = Files.readString(file);
        assertThat(whole).contains("\"images\":[],");
        // as an earlier version of the app wrote it: a prompt had no pictures to speak of
        Files.writeString(file, whole.replace("\"images\":[],", ""));

        assertThat(store.load(ID)).contains(session);
        assertThat(store.load(ID).orElseThrow().turns().get(0).images()).isEmpty();
    }

    @Test
    void switchedOffItKeepsNothing() {
        FileSessionStoreAdapter off = new FileSessionStoreAdapter(home.toString(), false, mapper);
        off.save(session(ID, "hello", THEN));

        assertThat(home.resolve("sessions")).doesNotExist();
        assertThat(off.load(ID)).isEmpty();
        assertThat(off.list()).isEmpty();
        assertThat(off.place()).isNull();
    }

    private static SavedSession session(String id, String title, Instant updated) {
        Findings findings = new Findings("Pricing refuses connections", "The service name changed", List.of(
                new Findings.Location("src/main/resources/application.yml", 14, "the old host")), List.of("Connection refused"),
                "Point it at pricing-v2", 80, List.of("whether staging has the same problem"));
        List<PromptEvent> events = List.of(
                new PromptEvent.Chunk("Looking."),
                new PromptEvent.ToolCall("c1", "triage_run_command", Map.of("command", "git log -3", "cwd", "checkout")),
                new PromptEvent.ApprovalRequested("c1", "ask", "It runs a command on this Mac."),
                new PromptEvent.ApprovalResolved("c1", true, PromptEvent.ApprovalResolved.BY_PERSON),
                new PromptEvent.ToolResult("c1", "triage_run_command", "abc123 Fix pricing URL", "ok"),
                new PromptEvent.Question("q1", "Which environment?", List.of("prod", "staging"), "The logs differ."),
                new PromptEvent.Answered("q1", "prod", PromptEvent.Answered.BY_PERSON),
                new PromptEvent.Nudged(PromptEvent.Nudged.STOPPED_EARLY),
                new PromptEvent.Reported("r1", findings),
                new PromptEvent.Parsed("Pricing is down", 80),
                new PromptEvent.ParseError("not JSON"),
                new PromptEvent.Done("gpt", 3, 4200L, "agent-session-1"));
        // one time for each event, a second apart
        List<Long> times = java.util.stream.LongStream.range(0, events.size()).map(index -> updated.toEpochMilli() + index * 1000)
                .boxed().toList();
        SavedTurn turn = new SavedTurn("turn-1", title, List.of("triage-openshift-issue"), "copilot", "Copilot", null, false,
                true, false, updated, events, times);
        List<Message> transcript = List.of(
                Message.user(title),
                Message.assistant("Looking.", List.of(new Message.Call("c1", "triage_run_command", Map.of("command", "git log -3")))),
                Message.results(List.of(new Message.Result("c1", "triage_run_command", "abc123 Fix pricing URL"))));
        SessionSummary summary = new SessionSummary(id, title, THEN, updated, 1, turn.state(), "Copilot", List.of("checkout"),
                List.of("prod"));
        return new SavedSession(SavedSession.VERSION, summary, "copilot", "agent-session-1", transcript, List.of(turn));
    }
}
