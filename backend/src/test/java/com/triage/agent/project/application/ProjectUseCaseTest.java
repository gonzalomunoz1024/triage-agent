package com.triage.agent.project.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.project.domain.Project;
import com.triage.agent.project.domain.ProjectCluster;
import com.triage.agent.project.domain.ProjectDraft;
import com.triage.agent.project.domain.ProjectList;
import com.triage.agent.project.domain.ProjectRepo;
import com.triage.agent.project.ports.outbound.ProjectStorePort;

class ProjectUseCaseTest {

    private static final Instant START = Instant.parse("2026-11-28T10:00:00Z");

    /** A clock the test moves by hand. */
    private static final class Hands extends Clock {
        Instant now = START;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** Keeps projects in memory, in the order they were saved first. */
    private static final class Memory implements ProjectStorePort {
        final Map<String, Project> kept = new LinkedHashMap<>();

        @Override
        public void save(Project project) {
            kept.put(project.id(), project);
        }

        @Override
        public Optional<Project> load(String id) {
            return Optional.ofNullable(kept.get(id));
        }

        @Override
        public List<Project> list() {
            return new ArrayList<>(kept.values());
        }

        @Override
        public boolean delete(String id) {
            return kept.remove(id) != null;
        }

        @Override
        public String place() {
            return "/home/me/.triage-agent/projects";
        }
    }

    private final Hands clock = new Hands();
    private final Memory store = new Memory();
    private final ProjectUseCase useCase = new ProjectUseCase(store, clock);

    @Test
    void aNewProjectIsKeptCheckedUnderAnIdOfItsOwn() {
        Project project = useCase.create(draft("  Checkout  ", "https://me:s3cret@github.com/acme/checkout.git")).block();

        assertThat(project.id()).matches("[0-9a-f-]{36}");
        assertThat(project.name()).isEqualTo("Checkout");
        assertThat(project.repos()).containsExactly(new ProjectRepo("checkout", "https://github.com/acme/checkout.git", "main"));
        assertThat(project.clusters()).containsExactly(new ProjectCluster("https://api.prod:6443", "prod", "Prod"));
        assertThat(project.skills()).containsExactly("what-changed");
        assertThat(project.agent()).isEqualTo("copilot");
        assertThat(project.createdAt()).isEqualTo(START).isEqualTo(project.updatedAt());
        assertThat(store.kept).containsExactly(Map.entry(project.id(), project));
        // the password went nowhere
        assertThat(store.kept.values().toString()).doesNotContain("s3cret");
    }

    @Test
    void theListIsSortedByNameIgnoringCase() {
        useCase.create(draft("pricing", null)).block();
        useCase.create(draft("Checkout", null)).block();
        useCase.create(draft("api gateway", null)).block();

        ProjectList list = useCase.list().block();

        assertThat(list.projects()).extracting(Project::name).containsExactly("api gateway", "Checkout", "pricing");
        assertThat(list.place()).isEqualTo("/home/me/.triage-agent/projects");
    }

    @Test
    void anUpdateKeepsTheIdAndWhenItWasMade() {
        Project made = useCase.create(draft("Checkout", null)).block();
        clock.now = START.plusSeconds(90);

        Project updated = useCase.update(made.id(), new ProjectDraft("Checkout and pricing",
                List.of(new ProjectRepo("checkout", null, null), new ProjectRepo("pricing", null, "develop")), null, null, null))
                .block();

        assertThat(updated.id()).isEqualTo(made.id());
        assertThat(updated.createdAt()).isEqualTo(START);
        assertThat(updated.updatedAt()).isEqualTo(START.plusSeconds(90));
        assertThat(updated.repos()).extracting(ProjectRepo::name).containsExactly("checkout", "pricing");
        assertThat(updated.clusters()).isEmpty();
        assertThat(updated.agent()).isNull();
        assertThat(store.kept).containsExactly(Map.entry(made.id(), updated));
    }

    @Test
    void aNameAnotherProjectHasIsRefusedButAProjectKeepsItsOwn() {
        Project checkout = useCase.create(draft("Checkout", null)).block();
        Project pricing = useCase.create(draft("Pricing", null)).block();

        assertThatThrownBy(() -> useCase.create(draft(" checkout ", null)).block())
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(e.getReason()).isEqualTo(
                            "A project called checkout already exists. Pick another name, or update that one.");
                });
        assertThatThrownBy(() -> useCase.update(pricing.id(), draft("CHECKOUT", null)).block())
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.CONFLICT));

        // keeping its own name, in another case even, is no clash
        assertThat(useCase.update(checkout.id(), draft("CheckOut", null)).block().name()).isEqualTo("CheckOut");
        assertThat(store.kept).hasSize(2);
    }

    @Test
    void aDraftThatCannotBeKeptKeepsNothing() {
        assertThatThrownBy(() -> useCase.create(new ProjectDraft("Empty", null, null, null, null)).block())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("at least one repository or cluster");
        assertThatThrownBy(() -> useCase.create(null).block()).isInstanceOf(IllegalArgumentException.class);
        assertThat(store.kept).isEmpty();
    }

    @Test
    void aProjectThatIsGoneCannotBeUpdatedOrDeleted() {
        Project made = useCase.create(draft("Checkout", null)).block();

        useCase.delete(made.id()).block();

        assertThat(store.kept).isEmpty();
        assertThatThrownBy(() -> useCase.delete(made.id()).block()).isInstanceOf(NoSuchElementException.class)
                .hasMessageContaining("There is no such project");
        assertThatThrownBy(() -> useCase.update(made.id(), draft("Checkout", null)).block())
                .isInstanceOf(NoSuchElementException.class);
        assertThat(store.kept).isEmpty();
    }

    private static ProjectDraft draft(String name, String origin) {
        return new ProjectDraft(name, List.of(new ProjectRepo("checkout", origin, "main")),
                List.of(new ProjectCluster("https://api.prod:6443", "prod", "Prod")), List.of("what-changed"), "copilot");
    }
}
