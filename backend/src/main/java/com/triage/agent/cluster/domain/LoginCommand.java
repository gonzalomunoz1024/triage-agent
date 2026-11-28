package com.triage.agent.cluster.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * An {@code oc login} the app is willing to run for the person: a browser sign-in to a cluster, or
 * the line the web console hands out under "Copy login command". Nothing else gets through, and a
 * password never does.
 *
 * @param server the cluster's API URL
 * @param args   what follows {@code oc}, one argument per item
 * @param web    true when the person signs in in their browser
 * @param shown  the command as it may be logged and displayed, with any token hidden
 */
public record LoginCommand(String server, List<String> args, boolean web, String shown) {

    private static final Pattern SERVER = Pattern.compile("https://[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::\\d{1,5})?/?");
    private static final Pattern BARE_HOST = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::\\d{1,5})?");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._~+/=-]{8,4096}");
    static final int MAX_INPUT_CHARS = 8_192;

    /**
     * @param input an API URL such as {@code https://api.east.example.com:6443}, or a whole
     *              {@code oc login --token=… --server=…} line
     * @throws IllegalArgumentException with a sentence for the person when the input is not one of those
     */
    public static LoginCommand parse(String input) {
        String text = input == null ? "" : input.strip();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("Give the cluster's API URL, for example https://api.<cluster>:6443.");
        }
        if (text.length() > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException("That is too long to be a login command.");
        }
        List<String> words = words(text);
        if (words.size() >= 2 && words.get(0).equals("oc") && words.get(1).equals("login")) {
            return fromCommand(words.subList(2, words.size()));
        }
        if (words.size() != 1) {
            throw new IllegalArgumentException(
                    "Give the cluster's API URL, or paste the whole line that starts with \"oc login\".");
        }
        return browser(server(words.get(0)), false);
    }

    private static LoginCommand fromCommand(List<String> flags) {
        String server = null;
        String token = null;
        boolean insecure = false;
        for (int i = 0; i < flags.size(); i++) {
            String flag = flags.get(i);
            String name = flag.contains("=") ? flag.substring(0, flag.indexOf('=')) : flag;
            String inline = flag.contains("=") ? flag.substring(flag.indexOf('=') + 1) : null;
            switch (name) {
                case "--server", "-s" -> server = inline != null ? inline : value(flags, ++i, name);
                case "--token" -> token = inline != null ? inline : value(flags, ++i, name);
                case "--web", "-w" -> {
                    // the default when there is no token
                }
                case "--insecure-skip-tls-verify" -> insecure = inline == null || inline.equalsIgnoreCase("true");
                case "--username", "-u", "--password", "-p" -> throw new IllegalArgumentException(
                        "Passwords are not accepted here. Give the API URL to sign in in your browser, or paste the "
                                + "line from the web console's \"Copy login command\".");
                default -> {
                    if (!name.startsWith("-") && server == null) {
                        server = flag;
                    } else {
                        throw new IllegalArgumentException("Only --server, --token, --web and "
                                + "--insecure-skip-tls-verify are accepted in a login command. Remove " + name + ".");
                    }
                }
            }
        }
        if (server == null) {
            throw new IllegalArgumentException("The login command has no --server.");
        }
        server = server(server);
        if (token == null) {
            return browser(server, insecure);
        }
        if (!TOKEN.matcher(token).matches()) {
            throw new IllegalArgumentException("The token in the login command does not look like a token.");
        }
        List<String> args = new ArrayList<>(List.of("login", "--token=" + token, "--server=" + server));
        if (insecure) {
            args.add("--insecure-skip-tls-verify=true");
        }
        return new LoginCommand(server, List.copyOf(args), false,
                "oc login --token=[hidden] --server=" + server + (insecure ? " --insecure-skip-tls-verify=true" : ""));
    }

    private static LoginCommand browser(String server, boolean insecure) {
        List<String> args = new ArrayList<>(List.of("login", "--web", "--server=" + server));
        if (insecure) {
            args.add("--insecure-skip-tls-verify=true");
        }
        return new LoginCommand(server, List.copyOf(args), true, "oc " + String.join(" ", args));
    }

    private static String value(List<String> flags, int index, String name) {
        if (index >= flags.size()) {
            throw new IllegalArgumentException(name + " has no value.");
        }
        return flags.get(index);
    }

    private static String server(String given) {
        String url = BARE_HOST.matcher(given).matches() ? "https://" + given : given;
        if (!SERVER.matcher(url).matches()) {
            throw new IllegalArgumentException("\"" + shorten(given) + "\" is not a cluster API URL. It should look "
                    + "like https://api.<cluster>:6443, with no path and no user name.");
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static String shorten(String text) {
        return text.length() <= 80 ? text : text.substring(0, 79) + "…";
    }

    /** Splits like a shell does for plain words and quotes. No expansion of any kind happens. */
    static List<String> words(String text) {
        List<String> words = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        boolean open = false;
        char quote = 0;
        for (char c : text.toCharArray()) {
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    word.append(c);
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
                open = true;
            } else if (Character.isWhitespace(c)) {
                if (open || !word.isEmpty()) {
                    words.add(word.toString());
                    word.setLength(0);
                    open = false;
                }
            } else {
                word.append(c);
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("A quote in the login command is not closed.");
        }
        if (open || !word.isEmpty()) {
            words.add(word.toString());
        }
        return words;
    }
}
