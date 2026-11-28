package com.triage.agent.devin.ports.inbound;

import java.nio.file.Path;
import java.util.List;

import com.triage.agent.devin.domain.DevinStatus;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.Playbook;
import com.triage.agent.devin.domain.RepoTarget;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Triage with Devin: the app gathers evidence on this Mac and Devin works in its own machines. */
public interface DevinTriageInboundPort {

    /** @param check also make one authenticated call to Devin */
    Mono<DevinStatus> status(boolean check);

    /** The organization's playbooks, for the picker. */
    Mono<List<Playbook>> playbooks();

    /** The playbook the app would generate for these repositories. */
    Playbook previewPlaybook(List<RepoTarget> repos);

    /**
     * Starts a triage: gathers evidence now and, unless the request asks to review first, sends it
     * to Devin and starts a session. Returns as soon as the triage exists.
     */
    Mono<DevinTriage> start(DevinTriageRequest request);

    /** Sends a triage that was stopped for review. */
    Mono<DevinTriage> launch(String id);

    List<DevinTriage> list();

    Mono<DevinTriage> get(String id);

    /** The triage now, then every change, until the caller stops listening. */
    Flux<DevinTriage> watch(String id);

    /** A follow-up message to Devin; wakes a suspended session. */
    Mono<DevinTriage> message(String id, String text);

    /** Stops gathering, or ends the Devin session. */
    Mono<DevinTriage> cancel(String id);

    /** Starts following a session again, after a lost connection or a refused check. */
    Mono<DevinTriage> refresh(String id);

    /** One gathered file, to show the user exactly what was (or will be) sent. */
    Mono<Path> evidenceFile(String id, String name);
}
