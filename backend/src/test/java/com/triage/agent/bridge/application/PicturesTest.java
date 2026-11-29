package com.triage.agent.bridge.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.triage.agent.bridge.adapters.outbound.SessionToolbeltAdapter;
import com.triage.agent.bridge.domain.AgentInfo;
import com.triage.agent.bridge.domain.AgentRun;
import com.triage.agent.bridge.domain.BridgeStatus;
import com.triage.agent.bridge.domain.BridgeTool;
import com.triage.agent.bridge.domain.ImageRef;
import com.triage.agent.bridge.domain.ImageUpload;
import com.triage.agent.bridge.domain.Message;
import com.triage.agent.bridge.domain.ModelInfo;
import com.triage.agent.bridge.domain.PromptAccepted;
import com.triage.agent.bridge.domain.PromptEvent;
import com.triage.agent.bridge.domain.PromptRequest;
import com.triage.agent.bridge.domain.SavedImage;
import com.triage.agent.bridge.domain.SavedTurn;
import com.triage.agent.bridge.ports.outbound.AgentPort;
import com.triage.agent.bridge.ports.outbound.BridgePort;
import com.triage.agent.bridge.ports.outbound.ImageStorePort;
import com.triage.agent.bridge.ports.outbound.SessionStorePort;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Pictures attached to a prompt: they are saved before the model hears of them, the model is told
 * where they are, the agent is handed the files, and the session keeps them.
 */
class PicturesTest {

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final String ALL = BridgeUseCase.ALL_TOOLSET;
    private static final String PNG = "data:image/png;base64,iVBORw0KGgo=";

    private ScriptedAgent agent;
    private Pictures pictures;
    private BridgeUseCase useCase;

    @BeforeEach
    void setUp() {
        agent = new ScriptedAgent();
        pictures = new Pictures();
        useCase = new BridgeUseCase(List.of(agent), agent, List.of(new SessionToolbeltAdapter()), List.of(), () -> null,
                SessionStorePort.NONE, pictures, Clock.fixed(Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC));
    }

    private static PromptRequest prompt(String text, String... names) {
        return new PromptRequest(text, null, false, ALL)
                .withImages(List.of(names).stream().map(name -> new ImageUpload(name, PNG)).toList());
    }

    private PromptAccepted submit(PromptRequest request) {
        return useCase.submit(request).block(WAIT);
    }

    private List<PromptEvent> events(PromptAccepted accepted) {
        return useCase.events(accepted.id()).collectList().block(WAIT);
    }

    @Test
    void picturesAreSavedAndTheModelIsToldWhereTheyAre() {
        PromptAccepted accepted = submit(prompt("why does login fail?", "Login Error.png", "console.png"));
        events(accepted);

        // the page learns what each picture is called now
        assertThat(accepted.images()).extracting(SavedImage::name, SavedImage::path).containsExactly(
                org.assertj.core.groups.Tuple.tuple("Login Error.png", "uploads/login-error.png"),
                org.assertj.core.groups.Tuple.tuple("console.png", "uploads/console.png"));

        AgentRun run = agent.runs.get(0);
        assertThat(run.prompt()).contains("why does login fail?").endsWith("""
                [Attached pictures]
                The person attached 2 pictures to this message. They are saved in the triage folder:
                - uploads/login-error.png
                - uploads/console.png
                You are shown them with this message when your model takes pictures. If you cannot see them, \
                say so plainly and do not guess what they show.""");
        // the agent is handed the files themselves
        assertThat(run.images()).containsExactly(
                new ImageRef("/home/me/triage-workspace/uploads/login-error.png", "image/png", "uploads/login-error.png"),
                new ImageRef("/home/me/triage-workspace/uploads/console.png", "image/png", "uploads/console.png"));
    }

    @Test
    void onePictureIsSpokenOfAsOne() {
        events(submit(prompt("what is this?", "dialog.png")));

        assertThat(agent.runs.get(0).prompt()).contains("The person attached a picture to this message. It is saved in "
                + "the triage folder:\n- uploads/dialog.png\nYou are shown it with this message when your model takes "
                + "pictures. If you cannot see it, say so plainly and do not guess what it shows.");
    }

    @Test
    void aMessageWithoutPicturesSaysNothingAboutPictures() {
        events(submit(prompt("why does login fail?")));

        assertThat(agent.runs.get(0).prompt()).doesNotContain("Attached pictures");
        assertThat(agent.runs.get(0).images()).isEmpty();
        assertThat(pictures.saved).isEmpty();
    }

    @Test
    void theSessionKeepsWhatWasTypedAndThePicturesApart() {
        PromptAccepted accepted = submit(prompt("why does login fail?", "login.png"));
        events(accepted);

        SavedTurn turn = useCase.session(accepted.conversation()).block(WAIT).turns().get(0);
        assertThat(turn.prompt()).isEqualTo("why does login fail?");
        assertThat(turn.images()).containsExactly(new SavedImage("login.png", "uploads/login.png", "image/png", 8));
    }

    @Test
    void aFollowUpToAnAgentThatTakesHistoryStillCarriesTheEarlierPictures() {
        PromptAccepted first = submit(prompt("why does login fail?", "login.png"));
        events(first);
        agent.reply(Flux.just(new PromptEvent.Chunk("The token expired."), new PromptEvent.Done("m", 0, null)));
        events(submit(prompt("and the second dialog?").in(first.conversation())));

        AgentRun followUp = agent.runs.get(1);
        // nothing new is attached, but the model still has the first message as it was said
        assertThat(followUp.images()).isEmpty();
        assertThat(followUp.prompt()).isEqualTo("and the second dialog?");
        Message opening = followUp.history().get(0);
        assertThat(opening.text()).contains("- uploads/login.png");
        assertThat(opening.images()).extracting(ImageRef::name).containsExactly("uploads/login.png");
    }

    @Test
    void anAgentWithItsOwnConversationIsOnlyHandedWhatIsNew() {
        agent.reply(Flux.just(new PromptEvent.Chunk("It expired."), new PromptEvent.Done("m", 0, null, "its-session")));
        PromptAccepted first = submit(prompt("why does login fail?", "login.png").withAgent("claude"));
        events(first);
        events(submit(prompt("this one too", "second.png").withAgent("claude").in(first.conversation())));

        AgentRun followUp = agent.runs.get(1);
        assertThat(followUp.session()).isEqualTo("its-session");
        assertThat(followUp.history()).isEmpty();
        assertThat(followUp.images()).extracting(ImageRef::name).containsExactly("uploads/second.png");
        assertThat(followUp.prompt()).startsWith("this one too").contains("- uploads/second.png")
                .doesNotContain("uploads/login.png");
    }

    @Test
    void aPictureThatIsRefusedStopsThePromptBeforeAnythingRuns() {
        pictures.refuse = "notes.pdf is not a PNG, JPEG, GIF or WebP picture.";

        assertThatThrownBy(() -> submit(prompt("look", "notes.pdf")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("notes.pdf is not a PNG, JPEG, GIF or WebP picture.");
        assertThat(agent.runs).isEmpty();
        assertThat(useCase.sessions().block(WAIT).sessions()).isEmpty();
    }

    @Test
    void moreThanTenPicturesInOneMessageAreRefused() {
        String[] eleven = IntStream.rangeClosed(1, 11).mapToObj(number -> "shot-" + number + ".png").toArray(String[]::new);

        assertThatThrownBy(() -> submit(prompt("look", eleven)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("Attach at most 10 pictures to one message.");
        assertThat(pictures.saved).isEmpty();
        assertThat(agent.runs).isEmpty();
    }

    @Test
    void anAppWithNowhereToKeepPicturesSaysSo() {
        BridgeUseCase bare = new BridgeUseCase(List.of(agent), agent, List.of(new SessionToolbeltAdapter()), () -> null,
                Clock.systemUTC());

        assertThatThrownBy(() -> bare.submit(prompt("look", "a.png")).block(WAIT))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("This app cannot take pictures with a prompt.");
        // and a prompt without pictures goes through as ever
        assertThat(bare.submit(prompt("hello")).block(WAIT).images()).isEmpty();
    }

    @Test
    void theNoteIsNothingForNoPictures() {
        assertThat(BridgeUseCase.imagesNote(List.of())).isEmpty();
    }

    /** Keeps nothing on disk: says where each picture would be. */
    private static final class Pictures implements ImageStorePort {
        final List<ImageUpload> saved = Collections.synchronizedList(new ArrayList<>());
        String refuse;

        @Override
        public Mono<List<SavedImage>> save(List<ImageUpload> images) {
            return Mono.fromSupplier(() -> {
                if (refuse != null && !images.isEmpty()) {
                    throw new IllegalArgumentException(refuse);
                }
                saved.addAll(images);
                return images.stream().map(image -> new SavedImage(image.name(),
                        "uploads/" + image.name().toLowerCase().replace(' ', '-'), "image/png", 8)).toList();
            });
        }

        @Override
        public ImageRef locate(SavedImage image) {
            return new ImageRef("/home/me/triage-workspace/" + image.path(), image.mimeType(), image.path());
        }
    }

    /** Plays back one scripted reply per run, and keeps what each run was handed. */
    private static final class ScriptedAgent implements AgentPort, BridgePort {
        final List<AgentRun> runs = Collections.synchronizedList(new ArrayList<>());
        final Deque<Flux<PromptEvent>> replies = new ArrayDeque<>();

        void reply(Flux<PromptEvent> reply) {
            replies.add(reply);
        }

        @Override
        public BridgeStatus status() {
            return new BridgeStatus(true, 1, Instant.EPOCH, false, Map.of(), List.of(), "token");
        }

        @Override
        public List<AgentInfo> agents() {
            // Copilot takes the history of a session; Claude keeps its own conversation
            return List.of(
                    new AgentInfo("copilot", "Copilot", true, null,
                            List.of(new ModelInfo("gpt", "GPT", "copilot", "gpt", "1", 64_000)), Map.of(), true),
                    new AgentInfo("claude", "Claude", true, null, List.of(), Map.of(), false));
        }

        @Override
        public List<BridgeTool> tools() {
            return List.of();
        }

        @Override
        public Flux<PromptEvent> run(AgentRun run, ToolExecutor toolExecutor) {
            runs.add(run);
            Flux<PromptEvent> reply = replies.poll();
            // a run nobody scripted answers in a sentence, so the app does not push it on
            return reply != null ? reply : Flux.just(new PromptEvent.Chunk("The login token expired at nine this "
                    + "morning, which is why every request after that was answered with a 401 and the page went "
                    + "back to the sign-in form."), new PromptEvent.Done("m", 0, null));
        }
    }
}
