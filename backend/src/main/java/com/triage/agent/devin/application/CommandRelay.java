package com.triage.agent.devin.application;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.EvidenceRequest;
import com.triage.agent.devin.domain.RelayOffer;

/**
 * The kinds of command this Mac runs for Devin, in the order they are asked whether a line is
 * theirs. Devin asks, this Mac runs, the answer goes back: this is the part that knows which kind
 * does the running. To let Devin ask for something new, write a {@link CommandKind} and add it to
 * the list this is built with, before the kind that takes every line.
 */
final class CommandRelay {

    private final List<CommandKind> kinds;

    CommandRelay(List<CommandKind> kinds) {
        this.kinds = List.copyOf(kinds);
    }

    /** Decides about one command line, by the first kind that takes it. Nothing runs here. */
    EvidenceRequest.Command plan(String line, CommandKind.Scope scope) {
        return kinds.stream().filter(kind -> kind.accepts(line)).findFirst()
                .map(kind -> kind.plan(line, scope))
                .orElseGet(() -> EvidenceRequest.Command.blocked("none", line, List.of(),
                        "The person's machine has no way to run this command."));
    }

    /**
     * Runs a command that was planned and approved, by the kind that planned it.
     *
     * @throws IllegalStateException when no kind of that name is known, as with a request saved by
     *                               another version of the app
     */
    EvidenceItem run(EvidenceRequest.Command command, CommandKind.Scope scope, CommandKind.Slot slot) {
        CommandKind kind = kinds.stream().filter(candidate -> candidate.id().equals(command.kind())).findFirst()
                .orElseThrow(() -> new IllegalStateException("This version of the app cannot run a command of the "
                        + "kind \"" + command.kind() + "\"."));
        return kind.run(command, scope, slot);
    }

    /** What the prompt tells Devin it can ask for in this triage, kind by kind; empty when nothing. */
    List<RelayOffer> offers(CommandKind.Scope scope) {
        return kinds.stream().map(kind -> kind.offer(scope)).flatMap(Optional::stream).toList();
    }

    /** For Devin, when nothing of a request could run: what the kinds it asked for do take. */
    String whatIsAllowed(EvidenceRequest request) {
        return kinds.stream()
                .filter(kind -> request.commands().stream().anyMatch(command -> kind.id().equals(command.kind())))
                .map(CommandKind::whatIsAllowed).filter(Objects::nonNull)
                .reduce((first, second) -> first + " " + second).orElse("");
    }
}
