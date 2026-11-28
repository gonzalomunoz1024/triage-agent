package com.triage.agent.devin.application;

import java.util.List;

import com.triage.agent.devin.domain.DevinApiException;
import com.triage.agent.devin.domain.PlaybookChoice;
import com.triage.agent.devin.domain.PlaybookInfo;
import com.triage.agent.devin.domain.PlaybookTemplate;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.devin.ports.outbound.DevinApiPort;
import com.triage.agent.devin.ports.outbound.TriageStorePort;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Decides which playbook a session runs with. The user's own playbook wins. Otherwise the app
 * writes one from the repositories, stores it in Devin once, and reuses it for later triages of the
 * same repositories. Devin is moving playbooks to Skills, and some organizations cannot create
 * playbooks through the API; then the text goes into the prompt instead, so the session is guided
 * the same way.
 */
@Slf4j
class PlaybookResolver {

    private final DevinApiPort devin;
    private final TriageStorePort store;

    PlaybookResolver(DevinApiPort devin, TriageStorePort store) {
        this.devin = devin;
        this.store = store;
    }

    Mono<PlaybookInfo> resolve(PlaybookChoice choice, List<RepoTarget> repos) {
        return switch (choice.mode()) {
            case NONE -> Mono.just(PlaybookInfo.none());
            case EXISTING -> existing(choice.playbookId());
            case GENERATE -> generated(repos, choice.customBody());
        };
    }

    private Mono<PlaybookInfo> existing(String playbookId) {
        if (playbookId == null) {
            return Mono.error(new IllegalArgumentException("Choose a playbook, or let the app generate one."));
        }
        return devin.playbook(playbookId)
                .map(found -> new PlaybookInfo(found.playbookId(), PlaybookInfo.Source.PROVIDED, found.title(), null,
                        null))
                .onErrorResume(DevinApiException.class, error -> {
                    if (error.status() == 404) {
                        return Mono.error(new IllegalArgumentException("Devin has no playbook " + playbookId
                                + " in this organization. Check the id, or let the app generate one."));
                    }
                    // could not look it up (permissions, a gateway that only allows sessions): use it anyway
                    log.info("could not look up playbook {}: {}", playbookId, error.getMessage());
                    return Mono.just(new PlaybookInfo(playbookId, PlaybookInfo.Source.PROVIDED, playbookId, null,
                            "Could not look the playbook up (" + error.getMessage() + "); it was passed to the "
                                    + "session anyway."));
                });
    }

    private Mono<PlaybookInfo> generated(List<RepoTarget> repos, String customBody) {
        String body = customBody != null ? customBody : PlaybookTemplate.body(repos);
        String title = PlaybookTemplate.title(repos);
        String key = PlaybookTemplate.key(repos, body);
        String known = store.playbookIds().get(key);

        Mono<PlaybookInfo> create = Mono.defer(() -> devin.createPlaybook(title, body, PlaybookTemplate.macro(key)))
                .map(created -> {
                    store.rememberPlaybook(key, created.playbookId());
                    return new PlaybookInfo(created.playbookId(), PlaybookInfo.Source.GENERATED, title, body, null);
                })
                .onErrorResume(DevinApiException.class, error -> {
                    if (error.transientFailure() && error.status() != 0 && error.status() < 500) {
                        return Mono.error(error);
                    }
                    log.info("could not create a playbook, putting it in the prompt: {}", error.getMessage());
                    return Mono.just(new PlaybookInfo(null, PlaybookInfo.Source.INLINE, title, body,
                            "Devin did not accept a new playbook (" + error.getMessage() + "), so its text was put "
                                    + "in the prompt instead."));
                });

        if (known == null) {
            return create;
        }
        return devin.playbook(known)
                .map(found -> new PlaybookInfo(found.playbookId(), PlaybookInfo.Source.REUSED, title, body, null))
                .onErrorResume(DevinApiException.class, error -> {
                    if (error.status() == 404) {
                        store.forgetPlaybook(key);
                        return create;
                    }
                    // cannot check; the id was valid when stored, so use it
                    return Mono.just(new PlaybookInfo(known, PlaybookInfo.Source.REUSED, title, body, null));
                });
    }
}
