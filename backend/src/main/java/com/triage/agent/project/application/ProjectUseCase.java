package com.triage.agent.project.application;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.Callable;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import com.triage.agent.project.domain.Project;
import com.triage.agent.project.domain.ProjectDraft;
import com.triage.agent.project.domain.ProjectList;
import com.triage.agent.project.ports.inbound.ProjectInboundPort;
import com.triage.agent.project.ports.outbound.ProjectStorePort;

import lombok.RequiredArgsConstructor;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * Keeps the person's projects. Changes are made one at a time, so two saves at once cannot both take
 * the same name.
 */
@Service
@RequiredArgsConstructor
public class ProjectUseCase implements ProjectInboundPort {

    static final Comparator<Project> BY_NAME = Comparator.comparing((Project project) -> project.name(),
            String.CASE_INSENSITIVE_ORDER).thenComparing(Project::name).thenComparing(Project::id);

    private final ProjectStorePort store;
    private final Clock clock;
    private final Object changes = new Object();

    @Override
    public Mono<ProjectList> list() {
        return offLoop(() -> new ProjectList(sorted(store.list()), store.place()));
    }

    @Override
    public Mono<Project> create(ProjectDraft draft) {
        return offLoop(() -> {
            ProjectDraft checked = checked(draft);
            synchronized (changes) {
                refuseTakenName(checked.name(), null);
                Instant now = now();
                Project project = Project.of(UUID.randomUUID().toString(), checked, now, now);
                store.save(project);
                return project;
            }
        });
    }

    @Override
    public Mono<Project> update(String id, ProjectDraft draft) {
        return offLoop(() -> {
            ProjectDraft checked = checked(draft);
            synchronized (changes) {
                Project before = store.load(id).orElseThrow(ProjectUseCase::missing);
                refuseTakenName(checked.name(), before.id());
                Project project = Project.of(before.id(), checked, before.createdAt(), now());
                store.save(project);
                return project;
            }
        });
    }

    @Override
    public Mono<Void> delete(String id) {
        return offLoop(() -> {
            synchronized (changes) {
                if (!store.delete(id)) {
                    throw missing();
                }
            }
            return Boolean.TRUE;
        }).then();
    }

    private static ProjectDraft checked(ProjectDraft draft) {
        if (draft == null) {
            throw new IllegalArgumentException("Send the project to save.");
        }
        return draft.checked();
    }

    /** Another project with this name, ignoring case, is a clash; the project itself keeping its name is not. */
    private void refuseTakenName(String name, String ownId) {
        String wanted = name.toLowerCase(Locale.ROOT);
        boolean taken = store.list().stream().anyMatch(
                other -> !other.id().equals(ownId) && other.name() != null && other.name().toLowerCase(Locale.ROOT).equals(wanted));
        if (taken) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A project called " + name + " already exists. Pick another name, or update that one.");
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private static List<Project> sorted(List<Project> projects) {
        return projects.stream().sorted(BY_NAME).toList();
    }

    private static NoSuchElementException missing() {
        return new NoSuchElementException("There is no such project any more. It may have been removed: "
                + "reload the list.");
    }

    private static <T> Mono<T> offLoop(Callable<T> work) {
        return Mono.fromCallable(work).subscribeOn(Schedulers.boundedElastic());
    }
}
