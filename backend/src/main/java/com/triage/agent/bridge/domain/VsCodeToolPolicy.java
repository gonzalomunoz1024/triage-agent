package com.triage.agent.bridge.domain;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides which calls to VS Code's tools and to the bridge's command tool may run without the
 * person saying yes.
 *
 * <ul>
 * <li>Tools that only look (read a file, search, list) run straight away.</li>
 * <li>Everything else waits for approval. Auto-run gives that approval.</li>
 * <li>A command that looks like it deletes, discards, pushes, changes a cluster, needs
 * administrator rights, sends data out or reads credentials always waits for the person, even
 * with auto-run on.</li>
 * </ul>
 *
 * The last list is pattern matching on a command line. It is a seat belt for auto-run, not a
 * sandbox: a command it does not recognise is treated as an ordinary one.
 */
public final class VsCodeToolPolicy {

    /** The command tool Triage Bridge runs itself. */
    public static final String RUN_COMMAND = "triage_run_command";
    /**
     * The most tools sent with one prompt. Copilot's models refuse a request that carries more
     * than 128, and this leaves a margin.
     */
    public static final int MAX_TOOLS_PER_PROMPT = 120;

    static final int MAX_SCANNED_CHARS = 20_000;

    /** Names are compared without their vendor prefix, case, underscores or dashes. */
    private static final Set<String> READ_ONLY = Set.of(
            "read", "readfile", "listdirectory", "listdir", "filesearch", "findfiles", "textsearch", "grepsearch",
            "findtextinfiles", "search", "codebase", "semanticsearch", "searchcodebase", "usages", "listcodeusages",
            "problems", "geterrors", "getchangedfiles", "changes", "terminallastcommand", "getterminallastcommand",
            "terminalselection", "getterminalselection", "getterminaloutput", "gettaskoutput", "getnotebooksummary",
            "readnotebookcelloutput", "viewimage", "think", "vscodeapi", "getvscodeapi", "getsearchviewresults",
            "searchresults", "testfailure", "readprojectstructure", "getprojectsetupinfo", "searchworkspacesymbols",
            "getdocinfo");

    private static final Pattern COMMAND_LIKE = Pattern
            .compile("terminal|command|execute|shell|task|runtest|notebookcell|subagent");
    private static final Pattern EDIT_LIKE = Pattern
            .compile("edit|create|insert|replace|patch|write|rename|delete|remove|new|memory|install");
    private static final Pattern NETWORK_LIKE = Pattern.compile("fetch|web|browser|github|http|url|open");

    private record Rule(String reason, Pattern pattern) {
    }

    private static Rule rule(String reason, String regex) {
        return new Rule(reason, Pattern.compile(regex, Pattern.CASE_INSENSITIVE));
    }

    /** A word that is a command or argument of its own, not part of a path or a longer flag. */
    private static String word(String alternatives) {
        return "(?<![\\w./-])(?:" + alternatives + ")(?![\\w.-])";
    }

    private static final String REST = "[^|;&\\n]*";

    private static final List<Rule> ALWAYS_ASK = List.of(
            rule("It deletes files", word("rm|rmdir|unlink|shred|srm|truncate")),
            rule("It deletes files", word("find") + REST + "\\s-delete\\b"),
            rule("It discards local changes", word("git") + REST + "\\s(?:clean\\b|reset\\s+--hard|checkout\\s+(?:--|\\.)(?:\\s|$)"
                    + "|restore\\b|stash\\s+(?:drop|clear)|branch\\s+-D\\b)"),
            rule("It pushes to a remote repository", word("git") + REST + "\\spush\\b"),
            rule("It changes something on GitHub", word("gh") + REST + "\\s(?:create|merge|close|delete|edit|comment|review"
                    + "|reopen|ready|rerun|cancel|sync|fork|rename|archive|transfer|set|run)\\b"),
            rule("It changes something on GitHub", word("gh") + "\\s+api\\b" + REST
                    + "(?:\\s-X|\\s--method|\\s-f|\\s-F|\\s--field|\\s--raw-field|\\s--input)"),
            rule("It may change a cluster", word("helm") + REST + "\\s(?:install|upgrade|uninstall|delete|rollback|push)\\b"),
            rule("It may change a cluster", word("argocd") + REST + "\\s(?:sync|delete|set|rollback|create|patch)\\b"),
            rule("It may change infrastructure", word("terraform|tofu|pulumi") + REST + "\\s(?:apply|destroy|import|taint|up)\\b"),
            rule("It runs with administrator rights", word("sudo|doas") + "|" + word("su") + "\\s+-"),
            rule("It downloads and runs code", word("curl|wget") + "[^;&\\n]*\\|\\s*(?:sudo\\s+)?(?:sh|bash|zsh|python3?|node|perl|ruby)\\b"),
            rule("It downloads and runs code", "(?:sh|bash|zsh)\\s+<\\(\\s*(?:curl|wget)\\b|" + word("eval")),
            rule("It stops processes or the machine", word("kill|killall|pkill|shutdown|reboot|halt")),
            rule("It stops processes or the machine", word("launchctl") + REST + "\\s(?:unload|remove|bootout|stop|disable)\\b"),
            rule("It changes disks, owners or system files", word("dd") + REST + "\\bof=|" + word("mkfs|chown")
                    + "|" + word("diskutil") + REST + "\\s(?:erase\\w*|partition\\w*|unmount\\w*|delete\\w*)\\b"
                    + "|" + word("chmod") + "\\s+-R\\b|>\\s*/(?:dev/(?!null)|etc/|usr/|System/|Library/)"),
            rule("It sends data out", word("curl|wget") + REST + "(?:\\s-d\\b|\\s-F\\b|\\s-T\\b|\\s--data|\\s--form|\\s--upload-file"
                    + "|\\s(?:-X|--request)\\s*(?:POST|PUT|PATCH|DELETE)\\b|\\s--post-data|\\s--post-file)"),
            rule("It sends data out", word("scp|sftp") + "|" + word("rsync") + REST + "\\S+:\\S|" + word("nc|ncat|sendmail|mail")),
            rule("It reads credentials", "\\.ssh/|\\.aws/|\\.kube/config|kubeconfig|\\.netrc|\\.npmrc|\\.docker/config|\\.m2/settings"
                    + "|id_rsa|id_ed25519|\\.gnupg|Keychains|bridge-token|(?<![\\w-])\\.env(?:\\.\\w+)?(?![\\w/])"),
            rule("It reads credentials", word("printenv") + "|(?:^|[|;&(]\\s*)env\\s*(?:$|[|;&)])" + "|" + word("security") + "\\s+(?:find|dump|export)"
                    + "|" + word("gh") + "\\s+auth\\s+token"));

    // ── oc and kubectl: anything that is not a known read-only verb may change a cluster ──

    private static final Pattern KUBE_CLI = Pattern
            .compile("(?<![\\w.-])(?:[\\w./~-]*/)?(oc|kubectl)(?![\\w.-])([^|;&\\n)`]*)");
    private static final Set<String> KUBE_VALUE_FLAGS = Set.of("-n", "--namespace", "--context", "--kubeconfig",
            "--server", "-s", "--cluster", "--user", "--as", "--as-group", "--token", "--request-timeout",
            "--cache-dir", "--certificate-authority", "--client-certificate", "--client-key", "--loglevel", "-v");
    private static final Set<String> KUBE_READ_VERBS = Set.of("get", "describe", "logs", "events", "status", "top",
            "version", "whoami", "api-resources", "api-versions", "explain", "projects", "project", "cluster-info",
            "diff", "help", "completion", "options");
    private static final Map<String, Set<String>> KUBE_READ_SUB_VERBS = Map.of(
            "rollout", Set.of("status", "history"),
            "adm", Set.of("top"),
            "auth", Set.of("can-i", "whoami"),
            "config", Set.of("get-contexts", "current-context", "get-clusters", "get-users", "view"));
    private static final Pattern KUBE_SECRET_VALUES = Pattern.compile(
            "(?i)\\bsecrets?\\b.*(?:\\s-o\\s*=?\\s*|\\s--output[=\\s]\\s*)(?!name\\b|wide\\b)\\S|"
                    + "(?:\\s-o\\s*=?\\s*|\\s--output[=\\s]\\s*)(?!name\\b|wide\\b)\\S+.*\\bsecrets?\\b");
    private static final Pattern KUBE_TOKEN = Pattern.compile("\\swhoami\\b.*\\s(?:-t|--show-token)\\b|\\sconfig\\s+view\\b.*\\s--raw\\b");

    private VsCodeToolPolicy() {
    }

    public static ToolRisk risk(String toolName, Map<String, Object> input) {
        String name = normalize(toolName);
        if (!RUN_COMMAND.equals(toolName) && READ_ONLY.contains(name)) {
            return ToolRisk.none();
        }
        if (RUN_COMMAND.equals(toolName) || COMMAND_LIKE.matcher(name).find()) {
            String text = RUN_COMMAND.equals(toolName)
                    ? String.valueOf(input == null ? "" : input.getOrDefault("command", ""))
                    : strings(input);
            String danger = dangerIn(text);
            return danger != null ? ToolRisk.alwaysAsk(danger) : ToolRisk.ask("It runs a command on your Mac");
        }
        if (EDIT_LIKE.matcher(name).find()) {
            return ToolRisk.ask("It changes files or settings");
        }
        if (NETWORK_LIKE.matcher(name).find()) {
            return ToolRisk.ask("It reaches out to the network");
        }
        return ToolRisk.ask("It is not on the read-only list");
    }

    /** @return why this command line always needs the person's own approval, or null */
    public static String dangerIn(String commandLine) {
        if (commandLine == null || commandLine.isBlank()) {
            return null;
        }
        String text = commandLine.length() > MAX_SCANNED_CHARS ? commandLine.substring(0, MAX_SCANNED_CHARS) : commandLine;
        for (Rule rule : ALWAYS_ASK) {
            if (rule.pattern().matcher(text).find()) {
                return rule.reason();
            }
        }
        return kubeDanger(text);
    }

    private static String kubeDanger(String text) {
        Matcher matcher = KUBE_CLI.matcher(text);
        while (matcher.find()) {
            String cli = matcher.group(1);
            String rest = matcher.group(2);
            List<String> words = new ArrayList<>();
            String[] tokens = rest.trim().split("\\s+");
            for (int i = 0; i < tokens.length && words.size() < 2; i++) {
                String token = tokens[i];
                if (token.isEmpty()) {
                    continue;
                }
                if (token.startsWith("-")) {
                    if (!token.contains("=") && KUBE_VALUE_FLAGS.contains(token)) {
                        i++;
                    }
                    continue;
                }
                words.add(token.toLowerCase(Locale.ROOT));
            }
            if (words.isEmpty()) {
                continue;
            }
            String verb = words.get(0);
            Set<String> readSubVerbs = KUBE_READ_SUB_VERBS.get(verb);
            if (readSubVerbs != null) {
                String subVerb = words.size() > 1 ? words.get(1) : "";
                if (!readSubVerbs.contains(subVerb)) {
                    return "It may change a cluster or your login (" + cli + " " + verb + (subVerb.isEmpty() ? "" : " " + subVerb) + ")";
                }
            } else if (!KUBE_READ_VERBS.contains(verb)) {
                return "It may change a cluster (" + cli + " " + verb + ")";
            }
            if (KUBE_SECRET_VALUES.matcher(rest).find() || KUBE_TOKEN.matcher(rest).find()) {
                return "It reads secret values or a token from a cluster";
            }
        }
        return null;
    }

    /** True for a tool that only looks, so its calls never wait for approval. */
    public static boolean readOnly(String toolName) {
        return !RUN_COMMAND.equals(toolName) && READ_ONLY.contains(normalize(toolName));
    }

    /**
     * Offered with the {@code vscode} toolset unless the person chose otherwise: the command tool
     * and VS Code's read-only tools.
     */
    public static boolean selectedByDefault(String toolName) {
        return RUN_COMMAND.equals(toolName) || readOnly(toolName);
    }

    static String normalize(String toolName) {
        String name = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        name = name.replaceFirst("^(?:copilot|vscode|github)[_-]", "").replaceFirst("[_-]internal$", "");
        return name.replaceAll("[^a-z0-9]", "");
    }

    /** Every string anywhere in the input, one per line. */
    private static String strings(Object value) {
        StringBuilder text = new StringBuilder();
        collect(value, text, 0);
        return text.toString();
    }

    private static void collect(Object value, StringBuilder out, int depth) {
        if (value == null || depth > 8 || out.length() > MAX_SCANNED_CHARS) {
            return;
        }
        if (value instanceof String string) {
            out.append(string).append('\n');
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(item -> collect(item, out, depth + 1));
        } else if (value instanceof Collection<?> list) {
            list.forEach(item -> collect(item, out, depth + 1));
        }
    }
}
