package com.triage.agent.cluster.domain;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One cluster the user can reach, whatever number of kubeconfig contexts point at it. {@code oc}
 * keeps one context per project the user has switched to, so a single login easily shows up as a
 * dozen contexts; a person thinks of it as one cluster.
 *
 * @param server     the API URL, which is what tells clusters apart
 * @param name       a short name for the screen, taken from the API host
 * @param login      the best state among its contexts, see {@link ClusterContext}
 * @param user       who the cluster says we are, when the login works
 * @param current    whether the kubeconfig's current context points here
 * @param context    the context to pass to {@code --context} for this cluster
 * @param namespaces the projects its contexts name
 * @param contexts   how many contexts point at this cluster
 */
public record ClusterLogin(String server, String name, String login, String user, boolean current, String context,
        List<String> namespaces, int contexts) {

    private static final List<String> BEST_FIRST = List.of(ClusterContext.LOGIN_OK, ClusterContext.LOGIN_EXPIRED,
            ClusterContext.LOGIN_UNREACHABLE, ClusterContext.LOGIN_UNKNOWN);

    /** The contexts as clusters, in the order their first context appears, the current one first. */
    public static List<ClusterLogin> group(List<ClusterContext> contexts) {
        Map<String, List<ClusterContext>> byServer = new LinkedHashMap<>();
        for (ClusterContext context : contexts) {
            String key = context.server() == null ? "context:" + context.name() : context.server();
            byServer.computeIfAbsent(key, ignored -> new ArrayList<>()).add(context);
        }
        List<ClusterLogin> clusters = new ArrayList<>();
        byServer.forEach((key, members) -> {
            ClusterContext best = members.get(0);
            Set<String> namespaces = new LinkedHashSet<>();
            boolean current = false;
            for (ClusterContext member : members) {
                if (rank(member) < rank(best) || (rank(member) == rank(best) && member.current())) {
                    best = member;
                }
                if (member.namespace() != null) {
                    namespaces.add(member.namespace());
                }
                current |= member.current();
            }
            String server = members.get(0).server();
            clusters.add(new ClusterLogin(server, shortName(server, members.get(0).name()), best.login(), best.user(),
                    current, best.name(), List.copyOf(namespaces), members.size()));
        });
        clusters.sort((left, right) -> Boolean.compare(right.current(), left.current()));
        return List.copyOf(clusters);
    }

    private static int rank(ClusterContext context) {
        int rank = BEST_FIRST.indexOf(context.login());
        return rank < 0 ? BEST_FIRST.size() : rank;
    }

    /** {@code https://api.east.example.com:6443} reads as {@code east.example.com}. */
    static String shortName(String server, String fallback) {
        if (server == null) {
            return fallback;
        }
        try {
            String host = URI.create(server).getHost();
            if (host == null || host.isEmpty()) {
                return fallback;
            }
            return host.startsWith("api.") && host.length() > 4 ? host.substring(4) : host;
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
