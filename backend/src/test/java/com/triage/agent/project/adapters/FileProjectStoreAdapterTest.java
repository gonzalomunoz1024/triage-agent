package com.triage.agent.project.adapters;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.triage.agent.project.adapters.outbound.FileProjectStoreAdapter;
import com.triage.agent.project.domain.Project;
import com.triage.agent.project.domain.ProjectCluster;
import com.triage.agent.project.domain.ProjectRepo;

class FileProjectStoreAdapterTest {

    private static final String ID = "0b0f7a4e-52a0-4b6e-9a57-6d3c1f0f2a11";
    private static final String OTHER = "7c1d2e3f-0000-4000-8000-123456789abc";
    private static final Instant THEN = Instant.parse("2026-11-28T10:00:00Z");

    @TempDir
    Path home;
    /** As the app's own is set up in application.yml. */
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).setSerializationInclusion(JsonInclude.Include.NON_NULL);
    private FileProjectStoreAdapter store;

    @BeforeEach
    void setUp() {
        store = new FileProjectStoreAdapter(home.toString(), mapper);
    }

    @Test
    void whatIsSavedComesBackAsItWas() {
        Project project = project(ID, "Checkout");
        store.save(project);

        assertThat(store.load(ID)).contains(project);
        assertThat(store.list()).containsExactly(project);
    }

    @Test
    void theFileIsReadableOnlyByItsOwnerAndNothingHalfWrittenIsLeft() throws IOException {
        store.save(project(ID, "Checkout"));

        Path file = home.resolve("projects").resolve(ID + ".json");
        assertThat(file).isRegularFile();
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file.getParent()))).isEqualTo("rwx------");
        try (var files = Files.list(file.getParent())) {
            assertThat(files).containsExactly(file);
        }
        assertThat(store.place()).isEqualTo(file.getParent().toString());
    }

    @Test
    void theFileLeavesOutWhatIsNotThereButKeepsEmptyLists() throws IOException {
        store.save(new Project(ID, "Bare", List.of(new ProjectRepo("checkout", null, null)), List.of(), List.of(), null, THEN, THEN));

        String json = Files.readString(home.resolve("projects").resolve(ID + ".json"));
        assertThat(json).contains("\"clusters\":[]", "\"skills\":[]", "\"createdAt\":\"2026-11-28T10:00:00Z\"")
                .doesNotContain("agent", "origin", "branch", "null");
    }

    @Test
    void aSaveReplacesWhatWasThereAndDeletingRemovesIt() {
        store.save(project(ID, "before"));
        store.save(project(ID, "after"));
        store.save(project(OTHER, "other"));

        assertThat(store.load(ID).orElseThrow().name()).isEqualTo("after");
        assertThat(store.list()).extracting(Project::name).containsExactlyInAnyOrder("after", "other");

        assertThat(store.delete(ID)).isTrue();
        assertThat(store.load(ID)).isEmpty();
        assertThat(store.list()).extracting(Project::name).containsExactly("other");
        assertThat(store.delete(ID)).isFalse();
    }

    @Test
    void filesThatAreNotProjectsAreLeftOutAndLeftAlone() throws IOException {
        store.save(project(ID, "a real one"));
        Path folder = home.resolve("projects");
        Files.writeString(folder.resolve("notes.json"), mapper.writeValueAsString(project("notes", "notes")));
        Files.writeString(folder.resolve(OTHER + ".json"), "this is not json");
        // a file under another project's name does not pass for that project
        Files.writeString(folder.resolve("aaaaaaaa-0000-4000-8000-000000000000.json"), mapper.writeValueAsString(project(ID, "x")));

        assertThat(store.list()).extracting(Project::name).containsExactly("a real one");
        assertThat(store.load(OTHER)).isEmpty();
        assertThat(store.load("aaaaaaaa-0000-4000-8000-000000000000")).isEmpty();
        assertThat(folder.resolve("notes.json")).exists();
    }

    @Test
    void anIdThatIsNotOneOfOursNeverBecomesAPath() throws IOException {
        Path outside = home.resolve("outside.json");
        Files.writeString(outside, mapper.writeValueAsString(project("../outside", "x")));

        assertThat(store.load("../outside")).isEmpty();
        assertThat(store.load("../../etc/passwd")).isEmpty();
        assertThat(store.load(null)).isEmpty();
        assertThat(store.delete("../outside")).isFalse();
        assertThat(outside).exists();
        assertThatThrownBy(() -> store.save(project("../outside", "x"))).isInstanceOf(IllegalArgumentException.class);
        assertThat(home.resolve("projects")).doesNotExist();
    }

    @Test
    void noFolderYetMeansNoProjects() {
        assertThat(store.list()).isEmpty();
        assertThat(store.load(ID)).isEmpty();
        assertThat(store.delete(ID)).isFalse();
    }

    private static Project project(String id, String name) {
        return new Project(id, name, List.of(new ProjectRepo("checkout", "https://github.com/acme/checkout.git", "main"),
                new ProjectRepo("pricing", null, null)),
                List.of(new ProjectCluster("https://api.prod:6443", "prod", "Prod")), List.of("what-changed"), "copilot", THEN,
                THEN.plusSeconds(60));
    }
}
