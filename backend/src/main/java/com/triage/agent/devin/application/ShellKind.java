package com.triage.agent.devin.application;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import com.triage.agent.bridge.domain.ToolRisk;
import com.triage.agent.bridge.domain.VsCodeToolPolicy;
import com.triage.agent.devin.domain.EvidenceItem;
import com.triage.agent.devin.domain.EvidenceRequest;
import com.triage.agent.devin.domain.EvidenceRequestParser;
import com.triage.agent.devin.domain.RelayOffer;
import com.triage.agent.devin.domain.RepoTarget;
import com.triage.agent.shared.OutputRedactor;
import com.triage.agent.shared.ProcessRunner;

/**
 * Any command line, run in a shell on this Mac in the repository workspace: a search in a
 * checkout, {@code git log}, an HTTP call with {@code curl} to something only this Mac can reach.
 * It takes every line no narrower kind takes.
 *
 * <p>The command runs with the person's own rights, as if they had typed it in Terminal. Nothing
 * here is a sandbox. What protects the person is that a command runs only once they said so, for
 * the request or with the switch that runs commands without asking, and that
 * {@link VsCodeToolPolicy#dangerIn} recognises the commands that must always be asked about:
 * deleting, pushing, changing a cluster, sending data out, reading credentials. It is the same
 * list that guards the commands Copilot asks for.
 *
 * <p>What a command prints leaves this Mac, so credentials in it are masked first. The command
 * gets nothing to read from, is stopped when it runs too long or prints too much, and does not see
 * the settings this app itself was started with: those hold the app's own credentials for Devin.
 */
final class ShellKind implements CommandKind {

    static final String ID = "shell";

    private static final String SWITCHED_OFF = "Running commands in a shell is switched off on the person's machine "
            + "(triage.devin.commands.shell). Only plain read-only oc commands can be asked for, one per line, "
            + "without pipes or other shell syntax.";
    /** Set for every command, so that nothing waits for a key or paints the output. */
    private static final Map<String, String> ENVIRONMENT = Map.of("TERM", "dumb", "NO_COLOR", "1", "PAGER", "cat",
            "GIT_PAGER", "cat", "GIT_TERMINAL_PROMPT", "0");
    private static final int MAX_FOLDERS = 12;

    private final Supplier<Path> workspace;
    private final boolean enabled;
    private final Duration timeout;
    private final int maxChars;
    private final UnaryOperator<String> redactMore;

    /**
     * @param workspace  the folder commands start in, asked for each time one runs
     * @param enabled    false when the person's settings switch this kind off
     * @param timeout    how long one command may run
     * @param maxChars   how much one command may print before it is stopped
     * @param redactMore masks whatever else the person wants hidden, on top of credentials
     */
    ShellKind(Supplier<Path> workspace, boolean enabled, Duration timeout, int maxChars,
            UnaryOperator<String> redactMore) {
        this.workspace = workspace;
        this.enabled = enabled;
        this.timeout = timeout;
        this.maxChars = maxChars;
        this.redactMore = redactMore;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean accepts(String line) {
        return true;
    }

    @Override
    public EvidenceRequest.Command plan(String line, Scope scope) {
        if (!enabled) {
            return EvidenceRequest.Command.blocked(ID, line, List.of(), SWITCHED_OFF);
        }
        if (line.length() > EvidenceRequestParser.MAX_LINE_CHARS) {
            return EvidenceRequest.Command.blocked(ID, line.substring(0, 200) + "…", List.of(), "The command is longer "
                    + "than " + EvidenceRequestParser.MAX_LINE_CHARS + " characters. Ask for a shorter one.");
        }
        if (line.chars().anyMatch(c -> c < 0x20 && c != '\t' || c == 0x7f)) {
            return EvidenceRequest.Command.blocked(ID, line.replaceAll("\\p{Cntrl}", " "), List.of(), "The command "
                    + "holds control characters. Write it as one plain line.");
        }
        return EvidenceRequest.Command.runnable(ID, line, List.of(), risk(line), false);
    }

    /**
     * How freely a command line may run. The switch that runs commands without asking covers an
     * ordinary one; one the seat belt knows as risky always waits for the person.
     */
    static ToolRisk risk(String line) {
        String danger = VsCodeToolPolicy.dangerIn(line);
        if (danger != null) {
            return ToolRisk.alwaysAsk(danger);
        }
        if (VsCodeToolPolicy.runsKubeCli(line)) {
            // a plain oc line is checked word by word against the read-only rules; through a shell it is not
            return ToolRisk.alwaysAsk("It runs oc through a shell, where the read-only rules for oc are not applied");
        }
        return ToolRisk.ask("It runs a command on your Mac");
    }

    @Override
    public EvidenceItem run(EvidenceRequest.Command command, Scope scope, Slot slot) {
        if (!enabled) {
            // planned while it was on, approved after the setting changed
            throw new IllegalStateException("Running commands in a shell is switched off on this Mac "
                    + "(triage.devin.commands.shell).");
        }
        String line = command.line();
        StringBuilder text = new StringBuilder("$ ").append(line).append('\n');
        boolean ok = false;
        long started = System.nanoTime();
        try {
            Path directory = Files.createDirectories(workspace.get());
            ProcessRunner.Output output = ProcessRunner.run(new ProcessRunner.Start(List.of(shell(), "-lc", line),
                    directory, ENVIRONMENT, ShellKind::ownSetting, true, maxChars, timeout));
            String printed = output.stdout().strip();
            text.append(printed.isEmpty() ? "(no output)" : printed).append('\n');
            if (output.timedOut()) {
                text.append("[stopped: still running after ").append(timeout.toSeconds()).append(" seconds]");
            } else if (output.truncated()) {
                text.append("[stopped: too much output. Narrow the command, for example with head, tail or grep.]");
            } else {
                text.append(String.format(Locale.ROOT, "[exit code %d, %.1f s]", output.exitCode(),
                        (System.nanoTime() - started) / 1_000_000_000.0));
                ok = output.exitCode() == 0;
            }
        } catch (IOException e) {
            text.append("[not run: the shell could not be started: ").append(e.getMessage()).append(']');
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Stopped before the command finished.", e);
        }
        // what the command printed leaves this Mac: credentials are masked first, then what the person added
        byte[] bytes = (redactMore.apply(OutputRedactor.redact(text.toString())) + "\n").getBytes(StandardCharsets.UTF_8);
        String name = slot.fileName(String.join("-", nameWords(line)));
        try {
            Files.write(slot.folder().resolve(name), bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new EvidenceItem(name, EvidenceItem.Kind.COMMAND, "Asked for after the triage started", line,
                bytes.length, ok);
    }

    /**
     * The person's own shell, started as a login shell so that it finds what their Terminal finds:
     * an app started from Finder has a short PATH. It is how the VS Code extension runs commands too.
     */
    static String shell() {
        List<String> candidates = new ArrayList<>();
        String own = System.getenv("SHELL");
        if (own != null && !own.isBlank()) {
            candidates.add(own);
        }
        candidates.addAll(List.of("/bin/zsh", "/bin/sh"));
        return candidates.stream().filter(candidate -> Files.isExecutable(Path.of(candidate))).findFirst()
                .orElse("/bin/sh");
    }

    /**
     * A variable this app reads its own settings from. Those can hold the app's credentials for
     * Devin (TRIAGE_DEVIN_TOKEN, TRIAGE_DEVIN_OAUTH_CLIENT_SECRET, APP_TOKEN_DEVIN), and Spring reads
     * any setting from SPRING_APPLICATION_JSON. A command Devin asked for has no use for them.
     */
    static boolean ownSetting(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        return upper.startsWith("TRIAGE_") || upper.startsWith("APP_TOKEN_") || upper.equals("SPRING_APPLICATION_JSON");
    }

    /** The first words of a command that are not flags, to name its file by. */
    private static List<String> nameWords(String line) {
        return EvidenceRequestParser.words(line).stream()
                .filter(word -> !word.startsWith("-") && word.matches("[A-Za-z0-9._/-]{1,40}"))
                .map(word -> word.substring(word.lastIndexOf('/') + 1))
                .filter(word -> !word.isEmpty())
                .limit(3).toList();
    }

    @Override
    public Optional<RelayOffer> offer(Scope scope) {
        if (!enabled) {
            return Optional.empty();
        }
        List<String> folders = folders(scope.repos());
        String first = folders.isEmpty() ? "<folder>" : folders.get(0);
        String where = folders.isEmpty()
                ? "It may hold checkouts of the repositories; ask for ls to see which."
                : "These repositories are checked out there, as the person has them, each in its own folder: "
                        + String.join(", ", folders) + ".";
        return Optional.of(new RelayOffer(
                List.of("grep -rn \"<text>\" " + first + "/", "git -C " + first + " log --oneline -15",
                        "curl -sS -i --max-time 20 https://<host>/<path>"),
                "Shell commands, for everything else only that machine can do: any command line, run in a shell "
                        + "with the person's own rights, in the folder that holds their repositories. " + where
                        + " Search or read a checkout, look at git history, or make an HTTP call with curl to a "
                        + "service you cannot reach from where you are. Pipes work. Each command gets nothing to "
                        + "read from, is stopped after " + timeout.toSeconds() + " seconds, and comes back with its "
                        + "exit code. Ask only for commands that look: one that deletes, pushes, changes a cluster, "
                        + "sends data out (curl with a body, or with a method other than GET) or reads credentials "
                        + "always waits for the person, and so does oc or kubectl inside a pipe. Make your own "
                        + "changes in your own machine, not there."));
    }

    /** The folders of the triage's repositories in the workspace, by name, for the ones that are there. */
    private List<String> folders(List<RepoTarget> repos) {
        Path root;
        try {
            root = workspace.get().toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (RepoTarget repo : repos) {
            String named = repo.localPath() != null ? repo.localPath() : repo.shortName();
            if (named.isEmpty()) {
                continue;
            }
            try {
                Path folder = root.resolve(named.replaceFirst("^~", System.getProperty("user.home", "~"))).normalize();
                // a checkout somewhere else on this Mac is not named: its path says more than Devin needs
                if (folder.startsWith(root) && !folder.equals(root) && Files.isDirectory(folder)) {
                    String name = root.relativize(folder).toString();
                    if (!names.contains(name) && names.size() < MAX_FOLDERS) {
                        names.add(name);
                    }
                }
            } catch (RuntimeException e) {
                // a path that cannot be read as one names no folder
            }
        }
        return names;
    }
}
