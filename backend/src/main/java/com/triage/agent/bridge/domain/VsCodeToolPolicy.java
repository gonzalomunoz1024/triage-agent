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
 * sandbox: a command it does not recognise is treated as an ordinary one. It looks at what the
 * shell would run, not at what a command is merely given: the text of a commit message, a search
 * pattern or a file written with a here-document is data, and a risky word in it stops nothing.
 *
 * <p>VS Code's own tools for changing files and running things are not offered at all, see
 * {@link #chatOnly}: they were written for VS Code's chat view and fail, or ask in a VS Code
 * dialog, when they are called from anywhere else. The app has tools of its own for both.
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

    /**
     * Where the name of a program stands: at the start, after an operator, or after a word that
     * runs what follows it. Assignments in front of it and a folder in front of its name are skipped.
     */
    private static final String AT_COMMAND = "(?:^|[|;&(){}`\\n]|\\$\\(|(?<![\\w./-])(?:then|do|else|elif|if|while|until|xargs|sudo|doas"
            + "|time|nohup|exec|command|builtin|nice|env|-exec|-execdir|-ok|-okdir|watch(?:\\s+-n\\s*[\\d.]+)?"
            + "|timeout(?:\\s+-\\S+)*\\s+[\\d.]+[smhd]?)(?:\\s+-\\S+(?:\\s+\\{\\})?)*\\s)\\s*"
            + "(?:[A-Za-z_]\\w*=\\S*\\s+)*[\"']?(?:[\\w.~-]*/)*";

    /** A program that is run, as opposed to the same word passed to another program. */
    private static String command(String alternatives) {
        return AT_COMMAND + "(?:" + alternatives + ")[\"']?(?![\\w.-])";
    }

    private static final String REST = "[^|;&\\n]*";

    /** Read from the command line once what is only data has been taken out, see {@link #scan}. */
    private static final List<Rule> ALWAYS_ASK = List.of(
            rule("It deletes files", command("rm|rmdir|unlink|shred|srm|truncate")),
            rule("It deletes files", command("find") + REST + "\\s-delete\\b"),
            rule("It discards local changes", command("git") + REST + "\\s(?:clean\\b|reset\\s+--hard|checkout\\s+(?:--|\\.)(?:\\s|$)"
                    + "|restore\\b|stash\\s+(?:drop|clear)|branch\\s+-D\\b)"),
            rule("It pushes to a remote repository", command("git") + REST + "\\spush\\b"),
            rule("It changes something on GitHub", command("gh") + REST + "\\s(?:create|merge|close|delete|edit|comment|review"
                    + "|reopen|ready|rerun|cancel|sync|fork|rename|archive|transfer|set|run)\\b"),
            rule("It changes something on GitHub", command("gh") + "\\s+api\\b" + REST
                    + "(?:\\s-X|\\s--method|\\s-f|\\s-F|\\s--field|\\s--raw-field|\\s--input)"),
            rule("It may change a cluster", command("helm") + REST + "\\s(?:install|upgrade|uninstall|delete|rollback|push)\\b"),
            rule("It may change a cluster", command("argocd") + REST + "\\s(?:sync|delete|set|rollback|create|patch)\\b"),
            rule("It may change infrastructure", command("terraform|tofu|pulumi") + REST + "\\s(?:apply|destroy|import|taint|up)\\b"),
            rule("It runs with administrator rights", command("sudo|doas") + "|" + command("su") + "\\s+-"),
            rule("It downloads and runs code", command("curl|wget") + "[^;&\\n]*\\|\\s*(?:sudo\\s+)?(?:sh|bash|zsh|python3?|node|perl|ruby)\\b"),
            rule("It downloads and runs code", "(?:sh|bash|zsh)\\s+<\\(\\s*(?:curl|wget)\\b|" + command("eval")),
            rule("It stops processes or the machine", command("kill|killall|pkill|shutdown|reboot|halt")),
            rule("It stops processes or the machine", command("launchctl") + REST + "\\s(?:unload|remove|bootout|stop|disable)\\b"),
            rule("It changes disks, owners or system files", command("dd") + REST + "\\bof=|" + command("mkfs(?:\\.\\w+)?|chown")
                    + "|" + command("diskutil") + REST + "\\s(?:erase\\w*|partition\\w*|unmount\\w*|delete\\w*)\\b"
                    + "|" + command("chmod") + "\\s+-R\\b|>\\s*/(?:dev/(?!null)|etc/|usr/|System/|Library/)"),
            rule("It sends data out", command("curl|wget") + REST + "(?:\\s-d\\b|\\s-F\\b|\\s-T\\b|\\s--data|\\s--form|\\s--upload-file"
                    + "|\\s(?:-X|--request)\\s*(?:POST|PUT|PATCH|DELETE)\\b|\\s--post-data|\\s--post-file)"),
            rule("It sends data out", command("scp|sftp") + "|" + command("rsync") + REST + "\\S+:\\S|" + command("nc|ncat|sendmail|mail")),
            rule("It runs a command on another machine", command("ssh")),
            rule("It reads credentials", command("printenv") + "|(?:^|[|;&(]\\s*)env\\s*(?:$|[|;&)])" + "|" + command("security") + "\\s+(?:find|dump|export)"
                    + "|" + command("gh") + "\\s+auth\\s+token"));

    /**
     * A file named .env, .env.local, .envrc: the name must start where a file name starts and end
     * where one ends. {@code import.meta.env}, {@code process.env.HOME} and the same written as a
     * search pattern, {@code import\.meta\.env}, are code, not files: a search for them in a
     * front-end project is as ordinary as a command gets.
     */
    private static final String DOT_ENV = "(?:^|(?<=[\\s/'\"=:(<>]))\\.env(?:rc|\\.[\\w-]+)*(?=$|[\\s'\";|&)<>,])";

    /**
     * Names of files that hold credentials, wherever they stand on the command line: a path is an
     * argument, not a command. A sentence in quotes that mentions one is not a path. The app's own
     * are among them: the token of the bridge, and the settings file with its sign-in for Devin.
     */
    private static final Rule CREDENTIAL_FILES = rule("It reads credentials",
            "\\.ssh/|\\.aws/|\\.kube/config|kubeconfig|\\.netrc|\\.npmrc|\\.docker/config|\\.m2/settings"
                    + "|id_rsa|id_ed25519|\\.gnupg|Keychains|bridge-token|devin\\.properties|" + DOT_ENV);

    // ── oc and kubectl: anything that is not a known read-only verb may change a cluster ──

    private static final Pattern KUBE_CLI = Pattern
            .compile(AT_COMMAND + "(oc|kubectl)[\"']?(?![\\w.-])([^|;&\\n)`]*)");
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
            // each string is read on its own: a quote left open in a note must not hide the command after it
            List<String> texts = RUN_COMMAND.equals(toolName)
                    ? List.of(String.valueOf(input == null ? "" : input.getOrDefault("command", "")))
                    : strings(input);
            for (String text : texts) {
                String danger = dangerIn(text);
                if (danger != null) {
                    return ToolRisk.alwaysAsk(danger);
                }
            }
            return ToolRisk.ask("It runs a command on your Mac");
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
        return dangerIn(commandLine, 0);
    }

    private static String dangerIn(String commandLine, int depth) {
        if (commandLine == null || commandLine.isBlank()) {
            return null;
        }
        String text = commandLine.length() > MAX_SCANNED_CHARS ? commandLine.substring(0, MAX_SCANNED_CHARS) : commandLine;
        Scan scan = scan(text);
        for (Rule rule : ALWAYS_ASK) {
            if (rule.pattern().matcher(scan.commands()).find()) {
                return rule.reason();
            }
        }
        if (CREDENTIAL_FILES.pattern().matcher(scan.commands()).find()) {
            return CREDENTIAL_FILES.reason();
        }
        String kube = kubeDanger(scan.commands());
        if (kube != null) {
            return kube;
        }
        if (depth < MAX_NESTING) {
            for (String inner : scan.nested()) {
                String danger = dangerIn(inner, depth + 1);
                if (danger != null) {
                    return danger;
                }
            }
        }
        return null;
    }

    // ── telling commands from data ───────────────────────────────────────────

    static final int MAX_NESTING = 3;
    /** A quoted argument this short and without a space is a name or a pattern, and is read as it is. */
    private static final int PLAIN_ARGUMENT_CHARS = 200;
    private static final Set<String> SHELLS = Set.of("sh", "bash", "zsh", "ksh", "dash", "fish");
    private static final Pattern SHELL_ON_LINE = Pattern.compile(AT_COMMAND + "(?:sh|bash|zsh|ksh|dash|fish)(?![\\w.-])");
    /** Words that run the program named after them. */
    private static final Set<String> RUNNERS = Set.of("sudo", "doas", "env", "exec", "command", "builtin", "nohup",
            "time", "nice", "xargs", "then", "do", "else", "elif", "if", "while", "until");
    private static final Pattern ASSIGNMENT = Pattern.compile("[A-Za-z_]\\w*=.*", Pattern.DOTALL);
    private static final Pattern RUN_FLAG = Pattern.compile("-[A-Za-z]*c");
    /** Characters that mean something to the shell when nothing quotes them. */
    private static final String OPERATORS = "|;&(){}`<>";
    private static final Pattern NOT_PLAIN = Pattern.compile("[|;&(){}`<>]");
    private static final Pattern HEREDOC = Pattern.compile("\\G<<(-?)[ \\t]*(['\"]?)([A-Za-z_][\\w.-]*)\\2");

    /**
     * A command line taken apart.
     *
     * @param commands what the shell runs, with its plain arguments. Taken out, because they are
     *                 data: quoted text that holds spaces, the bodies of here-documents, comments,
     *                 and the shell's own characters where a quote or a backslash makes them plain
     * @param nested   text a shell will run as commands of its own: the argument of {@code sh -c}
     *                 and {@code eval}, {@code $(...)} inside quotes, a here-document fed to a shell
     */
    record Scan(String commands, List<String> nested) {
    }

    private record Heredoc(String delimiter, boolean stripTabs, boolean quoted) {
    }

    static Scan scan(String text) {
        StringBuilder commands = new StringBuilder(text.length());
        List<String> nested = new ArrayList<>();
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        List<Heredoc> pending = new ArrayList<>();
        int lineStart = 0;
        int n = text.length();
        int i = 0;
        while (i < n) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < n && text.charAt(i + 1) != '\n') {
                // an escaped character is itself and nothing more: \| is not a pipe
                char escaped = text.charAt(i + 1);
                commands.append(OPERATORS.indexOf(escaped) >= 0 || escaped == '\'' || escaped == '"' ? '_' : escaped);
                word.append(escaped);
                i += 2;
                continue;
            }
            if (c == '\'' || c == '"') {
                int end = closing(text, i);
                String content = text.substring(i + 1, end);
                boolean run = runsItsArgument(words);
                if (run) {
                    nested.add(content);
                } else if (c == '"') {
                    nested.addAll(substitutions(content));
                }
                boolean plain = !run && content.length() <= PLAIN_ARGUMENT_CHARS && content.chars().noneMatch(Character::isWhitespace);
                // the shell's own characters are plain inside quotes: 'kill|rm' is a pattern, not a pipe
                commands.append(c).append(plain ? NOT_PLAIN.matcher(content).replaceAll("_") : "").append(c);
                word.append(plain ? content : "…");
                i = Math.min(n, end + 1);
                continue;
            }
            if (c == '#' && word.length() == 0 && (i == 0 || " \t\n;&|(".indexOf(text.charAt(i - 1)) >= 0)) {
                // a comment runs to the end of its line
                int end = text.indexOf('\n', i);
                i = end < 0 ? n : end;
                continue;
            }
            if (c == '<' && text.startsWith("<<<", i)) {
                // a here-string: one word or quoted text follows, not a document
                commands.append("<<<");
                i += 3;
                continue;
            }
            if (c == '<') {
                Matcher heredoc = HEREDOC.matcher(text);
                if (heredoc.find(i)) {
                    pending.add(new Heredoc(heredoc.group(3), !heredoc.group(1).isEmpty(), !heredoc.group(2).isEmpty()));
                    commands.append(heredoc.group());
                    i = heredoc.end();
                    continue;
                }
            }
            if (c == '\n') {
                flush(word, words);
                commands.append(c);
                i++;
                if (!pending.isEmpty()) {
                    // a here-document is commands only when the line that opens it hands it to a shell
                    boolean toShell = SHELL_ON_LINE.matcher(commands.substring(lineStart)).find();
                    for (Heredoc heredoc : pending) {
                        int[] body = heredocBody(text, i, heredoc);
                        String content = text.substring(i, body[0]);
                        if (toShell) {
                            nested.add(content);
                        } else if (!heredoc.quoted()) {
                            nested.addAll(substitutions(content));
                        }
                        i = body[1];
                    }
                    pending.clear();
                }
                words.clear();
                lineStart = commands.length();
                continue;
            }
            if ("|;&()".indexOf(c) >= 0) {
                flush(word, words);
                words.clear();
            } else if (Character.isWhitespace(c)) {
                flush(word, words);
            } else {
                word.append(c);
            }
            commands.append(c);
            i++;
        }
        return new Scan(commands.toString(), List.copyOf(nested));
    }

    private static void flush(StringBuilder word, List<String> words) {
        if (word.length() > 0) {
            words.add(word.toString());
            word.setLength(0);
        }
    }

    /** The index of the quote that closes the one at {@code open}, or the end of the text. */
    private static int closing(String text, int open) {
        char quote = text.charAt(open);
        for (int i = open + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && quote == '"') {
                i++;
            } else if (c == quote) {
                return i;
            }
        }
        return text.length();
    }

    /** True when the words so far hand the next quoted argument to a shell: {@code bash -c}, {@code eval}. */
    private static boolean runsItsArgument(List<String> words) {
        if (words.isEmpty()) {
            return false;
        }
        boolean shell = false;
        boolean first = true;
        for (String candidate : words) {
            String name = candidate.substring(candidate.lastIndexOf('/') + 1);
            // eval counts where it is the program, not where it is a word passed to another one
            if (first && !candidate.startsWith("-") && !ASSIGNMENT.matcher(candidate).matches() && !RUNNERS.contains(name)) {
                if (name.equals("eval")) {
                    return true;
                }
                first = false;
            }
            shell |= SHELLS.contains(name) || name.equals("su");
        }
        return shell && RUN_FLAG.matcher(words.get(words.size() - 1)).matches();
    }

    /** @return where the body ends, and where the text after its closing line starts */
    private static int[] heredocBody(String text, int from, Heredoc heredoc) {
        int lineStart = from;
        while (lineStart < text.length()) {
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0) {
                lineEnd = text.length();
            }
            String line = text.substring(lineStart, lineEnd);
            if (heredoc.stripTabs()) {
                line = line.replaceFirst("^\\t+", "");
            }
            if (line.equals(heredoc.delimiter())) {
                return new int[] { lineStart, Math.min(text.length(), lineEnd + 1) };
            }
            lineStart = lineEnd + 1;
        }
        return new int[] { text.length(), text.length() };
    }

    /** What stands inside {@code $(...)} and backticks: the shell runs it even inside double quotes. */
    private static List<String> substitutions(String text) {
        List<String> found = new ArrayList<>();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c == '\\') {
                i += 2;
            } else if (c == '`') {
                int end = text.indexOf('`', i + 1);
                if (end < 0) {
                    end = text.length();
                }
                found.add(text.substring(i + 1, end));
                i = end + 1;
            } else if (c == '$' && i + 1 < text.length() && text.charAt(i + 1) == '(') {
                int depth = 1;
                int end = i + 2;
                while (end < text.length() && depth > 0) {
                    char inner = text.charAt(end);
                    depth += inner == '(' ? 1 : inner == ')' ? -1 : 0;
                    end++;
                }
                found.add(text.substring(i + 2, depth == 0 ? end - 1 : end));
                i = end;
            } else {
                i++;
            }
        }
        return found;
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
                words.add(token.toLowerCase(Locale.ROOT).replaceAll("^[\"']+|[\"']+$", ""));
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

    /**
     * Whether a shell would run {@code oc} or {@code kubectl} somewhere on this command line: as the
     * command itself, behind a pipe, inside {@code sh -c} or {@code $(...)}. The word passed to
     * another program, as in {@code grep -rn kubectl .}, does not count.
     */
    public static boolean runsKubeCli(String commandLine) {
        return runsKubeCli(commandLine, 0);
    }

    private static boolean runsKubeCli(String commandLine, int depth) {
        if (commandLine == null || commandLine.isBlank()) {
            return false;
        }
        String text = commandLine.length() > MAX_SCANNED_CHARS ? commandLine.substring(0, MAX_SCANNED_CHARS) : commandLine;
        Scan scan = scan(text);
        if (KUBE_CLI.matcher(scan.commands()).find()) {
            return true;
        }
        return depth < MAX_NESTING && scan.nested().stream().anyMatch(inner -> runsKubeCli(inner, depth + 1));
    }

    /** True when the path looks like a file that holds credentials: a key, a login file, a .env file. */
    public static boolean credentialFile(String path) {
        return path != null && CREDENTIAL_FILES.pattern().matcher(path).find();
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

    /** Every string anywhere in the input. */
    private static List<String> strings(Object value) {
        List<String> texts = new ArrayList<>();
        collect(value, texts, 0);
        return texts;
    }

    private static void collect(Object value, List<String> out, int depth) {
        if (value == null || depth > 8 || out.size() > 200) {
            return;
        }
        if (value instanceof String string) {
            out.add(string);
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(item -> collect(item, out, depth + 1));
        } else if (value instanceof Collection<?> list) {
            list.forEach(item -> collect(item, out, depth + 1));
        }
    }

    // ── VS Code's tools that only work in its chat view ──────────────────────

    /** VS Code's and Copilot's own tools for changing files and running things, by their plain names. */
    private static final Set<String> CHAT_ONLY = Set.of(
            "replacestring", "replacestringinfile", "multireplacestring", "multireplacestringinfile", "insertedit",
            "inserteditintofile", "applypatch", "createfile", "createdirectory", "editfile", "editfiles",
            "editnotebook", "editnotebookfile", "createnewjupyternotebook", "createnewworkspace", "newworkspace",
            "runinterminal", "runtask", "createandruntask", "runtests", "runnotebookcell", "runvscodecommand",
            "installextension", "runsubagent", "managetodolist", "todolist", "todos", "switchagent",
            "updateuserpreferences", "memory");
    private static final Pattern OWN_TOOL = Pattern.compile("^(?:copilot|vscode)[_-]", Pattern.CASE_INSENSITIVE);
    /** How a tool says that it was called without the chat it expects. */
    private static final Pattern NEEDS_CHAT = Pattern.compile(
            "(?i)invocation ?token|chat (?:session|request|context|response)|no (?:active )?chat"
                    + "|prompt ?context|outside (?:of )?(?:a |the )?chat|(?:invalid|missing|no) stream");
    /** All that Copilot's own tools say when the chat they write into is not there. */
    private static final Pattern BARE_REFUSAL = Pattern.compile("(?i)invalid (?:input|stream)\\.?");
    private static final Pattern FAILURE = Pattern.compile("(?s)^VS Code could not run \\S+: (.*?)(?:\\. Some of VS Code's tools|$)");

    /**
     * True for a tool of VS Code or Copilot itself that changes files or runs something. These were
     * written for VS Code's chat view: called from outside it they fail with "Invalid input", or
     * stop to ask in a dialog in VS Code that this app can neither see nor answer. They are not
     * offered; the app's own tools (triage_run_command, edit_file, write_file) do the same work
     * under the app's approval rules. Tools of other extensions and of MCP servers are not touched.
     */
    public static boolean chatOnly(String toolName) {
        if (toolName == null || RUN_COMMAND.equals(toolName)) {
            return false;
        }
        String name = normalize(toolName);
        if (READ_ONLY.contains(name)) {
            return false;
        }
        return CHAT_ONLY.contains(name)
                || (OWN_TOOL.matcher(toolName).find() && (EDIT_LIKE.matcher(name).find() || COMMAND_LIKE.matcher(name).find()));
    }

    /**
     * Whether what a VS Code tool answered says that it cannot work outside the chat view, so that
     * offering it again would only waste the model's next step. A bare "Invalid input" counts for
     * VS Code's and Copilot's own tools only: from another extension's tool it is far more likely
     * to mean that the model sent the wrong input, which the next call can put right.
     *
     * @param output what Triage Bridge sent back for the failed call
     */
    public static boolean failedForWantOfChat(String toolName, String output) {
        if (toolName == null || output == null) {
            return false;
        }
        Matcher failure = FAILURE.matcher(output);
        if (!failure.find()) {
            return false;
        }
        String reason = failure.group(1).strip();
        return NEEDS_CHAT.matcher(reason).find()
                || (OWN_TOOL.matcher(toolName).find() && BARE_REFUSAL.matcher(reason).matches());
    }
}
