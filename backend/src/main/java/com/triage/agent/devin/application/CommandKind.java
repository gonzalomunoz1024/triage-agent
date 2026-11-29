package com.triage.agent.devin.application;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import com.triage.agent.devin.domain.ClusterTarget;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.EvidenceRequest;
import com.triage.agent.devin.domain.RelayOffer;
import com.triage.agent.devin.domain.RepoTarget;

/**
 * One kind of command this Mac can run for Devin. Devin works in its own machines, so it asks: a
 * line in a request block. A kind says whether a line is its own, decides whether and how freely
 * it may run, runs it, and tells Devin in the prompt what it offers.
 *
 * <p>Everything else about a request is the same for every kind and lives in
 * {@link DevinTriageUseCase}: reading the block, asking the person, the switches that run without
 * asking, sending the answer. So a new kind of command is one class that implements this and one
 * line where {@link CommandRelay} is put together.
 */
interface CommandKind {

    /**
     * What a kind may know about the triage a command belongs to.
     *
     * @param cluster where the problem shows; never null, but it may name no namespace
     * @param repos   the repositories the triage is about
     */
    record Scope(ClusterTarget cluster, List<RepoTarget> repos) {

        public Scope {
            cluster = cluster == null ? ClusterTarget.none() : cluster;
            repos = repos == null ? List.of() : List.copyOf(repos);
        }
    }

    /**
     * Where the output of one command is kept: the file is {@code <prefix><sequence>-<words>.txt} in
     * {@code folder}, so the files of one request sort in the order they were asked for.
     */
    record Slot(Path folder, String prefix, int sequence) {

        String fileName(String words) {
            String slug = words.replaceAll("[^A-Za-z0-9._-]+", "_");
            return String.format("%s%02d-%s.txt", prefix, sequence, slug.isEmpty() ? "command" : slug);
        }
    }

    /** The name kept with each command of this kind, see {@link EvidenceRequest.Command#kind()}. */
    String id();

    /**
     * Whether a command line is one of this kind. The kinds are asked in the order they are
     * registered and the first that says yes plans the line, so a narrow kind stands before a
     * general one.
     */
    boolean accepts(String line);

    /**
     * Decides about one line: refused with a reason Devin can act on, or runnable with how freely,
     * see {@link EvidenceRequest.Command#risk()}. Nothing runs here.
     */
    EvidenceRequest.Command plan(String line, Scope scope);

    /**
     * Runs a command this kind planned and keeps what it printed as an evidence file, with
     * credentials masked. Blocks until the command ends or is stopped. A command that fails is not
     * an error: the file then holds what went wrong, and the item says it did not succeed.
     */
    EvidenceItem run(EvidenceRequest.Command command, Scope scope, Slot slot);

    /** What the prompt tells Devin about this kind; empty when it has nothing to offer this triage. */
    Optional<RelayOffer> offer(Scope scope);

    /**
     * One sentence for Devin on what this kind does take, added to the answer when nothing of a
     * request could run; null when the reasons given for each command say enough.
     */
    default String whatIsAllowed() {
        return null;
    }
}
