package com.triage.agent.devin.ports.inbound;

import java.nio.file.Path;
import java.util.List;

import com.triage.agent.deploy.domain.DeployEnvironment;
import com.triage.agent.devin.domain.DevinCheck;
import com.triage.agent.devin.domain.DevinStatus;
import com.triage.agent.devin.domain.DevinTriage;
import com.triage.agent.devin.domain.DevinTriageRequest;
import com.triage.agent.devin.domain.ImageInput;
import com.triage.agent.devin.domain.Playbook;
import com.triage.agent.devin.domain.RepoTarget;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Triage with Devin: the app gathers evidence on this Mac and Devin works in its own machines. */
public interface DevinTriageInboundPort {

    /** @param check also make one authenticated call to Devin */
    Mono<DevinStatus> status(boolean check);

    /**
     * Tries everything the flow depends on from this Mac: the settings, an authenticated call, file
     * uploads, playbooks, the oc login and git.
     *
     * @param probeUploads also upload a tiny test file, the only way to learn whether uploads get through
     */
    Mono<List<DevinCheck>> checks(boolean probeUploads);

    /**
     * The environments a deploy repository releases to, each with its namespace and, when this Mac
     * has a login for its cluster, that login.
     *
     * @param repository the name of a repository in the workspace, or a folder on this Mac
     */
    Mono<List<DeployEnvironment>> environments(String repository);

    /** The organization's playbooks, for the picker. */
    Mono<List<Playbook>> playbooks();

    /** The playbook the app would generate for these repositories. */
    Playbook previewPlaybook(List<RepoTarget> repos);

    /**
     * Starts a triage: gathers evidence now and, unless the request asks to review first, sends it
     * to Devin and starts a session. Returns as soon as the triage exists.
     */
    Mono<DevinTriage> start(DevinTriageRequest request);

    /** Sends a triage that was stopped for review, or sends again one whose sending failed. */
    Mono<DevinTriage> launch(String id);

    /**
     * Sends the evidence messages that did not reach Devin when the session started, in their order,
     * into the running session. What arrives is no longer kept as unsent; a failure leaves the rest
     * to be sent again.
     */
    Mono<DevinTriage> sendMissing(String id);

    /** Runs the commands of a request that may run and sends the output to Devin. */
    Mono<DevinTriage> approve(String id, String requestId);

    /** Tells Devin the user will not run a request's commands. */
    Mono<DevinTriage> decline(String id, String requestId);

    /**
     * Runs commands the user typed and sends the output to Devin. Typing them is the approval.
     *
     * @param commandLines one command per entry: a read-only oc command, with or without the leading
     *                     {@code oc}, or any other command line, which runs in a shell on this Mac
     */
    Mono<DevinTriage> collect(String id, List<String> commandLines);

    /**
     * Switches running the read-only oc commands Devin asks for, inside the triage's own namespace
     * and cluster, without asking on or off.
     */
    Mono<DevinTriage> autoCollect(String id, boolean enabled);

    /**
     * Switches running the other commands Devin asks for without asking on or off. A command that
     * always asks (it deletes, pushes, changes a cluster, sends data out, reads credentials) still
     * waits for the user. Errors with IllegalStateException when the triage looks like production, or
     * when the settings switch such commands off.
     */
    Mono<DevinTriage> autoRun(String id, boolean enabled);

    /** The change Devin proposes as a unified diff, when it could not open a pull request. */
    Mono<String> patch(String id);

    List<DevinTriage> list();

    Mono<DevinTriage> get(String id);

    /** The triage now, then every change, until the caller stops listening. */
    Flux<DevinTriage> watch(String id);

    /** A follow-up message to Devin; wakes a suspended session. */
    Mono<DevinTriage> message(String id, String text);

    /**
     * A follow-up message with pictures, which are uploaded to Devin and go with it. The text may be
     * blank when there is at least one picture.
     */
    Mono<DevinTriage> message(String id, String text, List<ImageInput> images);

    /** Stops gathering, or ends the Devin session. */
    Mono<DevinTriage> cancel(String id);

    /** Starts following a session again, after a lost connection or a refused check. */
    Mono<DevinTriage> refresh(String id);

    /** One gathered file, to show the user exactly what was (or will be) sent. */
    Mono<Path> evidenceFile(String id, String name);
}
