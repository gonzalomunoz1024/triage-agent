package com.triage.agent.devin.application;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.cluster.domain.OcPolicy;
import com.triage.agent.devin.domain.ClusterTarget;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.EvidenceRequest;
import com.triage.agent.devin.domain.EvidenceRequestParser;
import com.triage.agent.devin.domain.RelayOffer;

/**
 * Read-only {@code oc} commands, run without a shell and with the person's own login. A line is
 * one of these when it is a plain {@code oc} or {@code kubectl} command: anything a shell would do
 * more with (a pipe, a redirect, a variable) is not, because here an argument is only ever an
 * argument.
 *
 * <p>The read-only rules of {@link OcPolicy} decide what may run at all. The namespace and cluster
 * of the triage are added, and a command that stays inside them is one the person can let run
 * without asking; one that looks elsewhere always waits for the person.
 */
final class OcKind implements CommandKind {

    private final EvidenceCollector collector;

    OcKind(EvidenceCollector collector) {
        this.collector = collector;
    }

    @Override
    public String id() {
        return EvidenceRequest.Command.OC;
    }

    @Override
    public boolean accepts(String line) {
        List<String> words = EvidenceRequestParser.words(line);
        return !words.isEmpty() && (words.get(0).equals("oc") || words.get(0).equals("kubectl"))
                && !EvidenceRequestParser.shellSyntax(line);
    }

    @Override
    public EvidenceRequest.Command plan(String line, Scope scope) {
        ClusterTarget target = scope.cluster();
        List<String> words = EvidenceRequestParser.commandLine(line);
        List<String> args = new ArrayList<>(words);
        String namespace = flagValue(args, "-n", "--namespace");
        String context = flagValue(args, "--context", "--context");
        boolean everywhere = args.contains("-A") || args.contains("--all-namespaces");
        if (namespace == null && !everywhere && target.namespace() != null) {
            args.addAll(List.of("-n", target.namespace()));
        }
        if (context == null && target.context() != null) {
            args.addAll(List.of("--context", target.context()));
        }
        String outside = outside(target, words, namespace, context, everywhere);
        String shown = words.isEmpty() ? line : "oc " + String.join(" ", words);
        if (OcPolicy.check(args) instanceof OcPolicy.Denied denied) {
            return new EvidenceRequest.Command(shown, args, false, denied.reason(), outside == null, null, null, id(),
                    null, null);
        }
        return EvidenceRequest.Command.runnable(id(), shown, args, outside == null
                ? ToolRisk.ask("It only reads, inside this triage's namespace")
                : ToolRisk.alwaysAsk(outside), outside == null);
    }

    /** Why a command looks beyond what the triage is about, for the person; null when it does not. */
    private static String outside(ClusterTarget target, List<String> words, String namespace, String context,
            boolean everywhere) {
        if (!target.present()) {
            return "This triage names no namespace, so it reads wherever your oc login points";
        }
        if (everywhere) {
            return "It reads from every namespace";
        }
        if (namespace != null && !namespace.equals(target.namespace())) {
            return "It reads from another namespace (" + namespace + ")";
        }
        if (context != null && !context.equals(target.context())) {
            return "It reads from another cluster login (" + context + ")";
        }
        if (!ofTriageWorkloads(target, words)) {
            return "It reads the logs of a pod that is not one of this triage's workloads";
        }
        return null;
    }

    /**
     * Logs of a pod that is not one of the triage's workloads may belong to another team, so they
     * are never collected without asking, even with auto-collect on. Other commands are not limited
     * here.
     */
    static boolean ofTriageWorkloads(ClusterTarget target, List<String> words) {
        List<String> names = EvidenceCollector.nameWords(words);
        if (names.isEmpty() || !names.get(0).equals("logs")) {
            return true;
        }
        List<String> workloads = target.workloads();
        if (workloads.stream().anyMatch(ClusterTarget::isSelector)) {
            // the pods of a selector are not known from here
            return true;
        }
        if (names.size() < 2) {
            // oc logs -l <selector>: only a selector of one of the workloads would do, and that is not known here
            return false;
        }
        String asked = names.get(1);
        String askedName = asked.substring(asked.indexOf('/') + 1);
        return workloads.stream().map(workload -> workload.substring(workload.indexOf('/') + 1))
                .anyMatch(name -> askedName.equals(name) || askedName.startsWith(name + "-"));
    }

    private static String flagValue(List<String> args, String shortName, String longName) {
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if ((arg.equals(shortName) || arg.equals(longName)) && i + 1 < args.size()) {
                return args.get(i + 1);
            }
            if (arg.startsWith(longName + "=")) {
                return arg.substring(longName.length() + 1);
            }
        }
        return null;
    }

    @Override
    public EvidenceItem run(EvidenceRequest.Command command, Scope scope, Slot slot) {
        // the cluster slice asks the read-only rules again before it runs anything, whatever a saved request says
        return collector.collectOne(scope.cluster(), slot.folder(), slot.prefix(), slot.sequence(), command.args());
    }

    @Override
    public Optional<RelayOffer> offer(Scope scope) {
        // without a namespace there is nothing of the triage's own to read: Devin is not told to ask
        return scope.cluster().present() ? Optional.of(RelayOffer.readOnlyOc()) : Optional.empty();
    }

    @Override
    public String whatIsAllowed() {
        return "The oc commands the person's machine runs are read-only: " + OcPolicy.ALLOWED_SUMMARY + ".";
    }
}
