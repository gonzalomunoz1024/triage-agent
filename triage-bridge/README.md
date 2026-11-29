# Triage Bridge

A small VS Code extension that lets the Triage Agent app on this Mac use the AI agents you already
have in VS Code, GitHub Copilot and Claude, and run tools here when the app asks. Copilot is
reached through VS Code's official Language Model API, Claude by running Claude Code in its
scripted mode. The extension talks only to the app on `127.0.0.1`.

## Install

```bash
code --install-extension triage-bridge-0.0.6.vsix
```

Reload VS Code. A **Triage Bridge** item appears in the status bar (bottom right).

## First use

1. Open the Command Palette and run **Triage Bridge: Ping Copilot**.
2. VS Code asks whether Triage Bridge may use Copilot's language models. Choose **Allow**.
3. A notification shows Copilot's answer and how many models are available.

After that, the Triage Agent app can send prompts whenever VS Code is open.

For Claude, install the **Claude Code** extension and sign in in its panel, then run **Triage
Bridge: Ping Claude**. It asks Claude one word and shows what came back.

## Sessions

The app keeps each conversation and sends what was said before with every new prompt: your
messages, the model's replies, and every tool call with its result. Copilot is given it as a
conversation, so a follow-up is answered by a model that still knows what it read. Before each
request the bridge checks the size against what the model can read, and cuts old tool output down
first when it does not fit. Claude continues Claude Code's own conversation instead.

## Pictures

A message in the app can carry pictures. The app saves each one as a file in its triage folder and
sends the extension the file's path with the prompt. The extension reads the file and shows it to
the model with the message it came with:

- **Copilot** gets it through the Language Model API, in front of the words. This needs a VS Code
  whose API can carry a picture; an older one cannot.
- **Claude** gets it inside the message Claude Code is handed. This needs a Claude Code that has
  `--input-format`.

A picture is shown when its file is a PNG, JPEG, GIF or WebP by its own first bytes and is at most
3.75 MB. When it cannot be shown, for one of these reasons or because the model refused the
request while it carried pictures, the model is told so in one line after your words and works
from the path instead. It is asked to say that it cannot see the picture, not to guess.

In a long session the pictures of older messages are left out first when the conversation outgrows
what the model can read. What was said about them stays.

## Commands

| Command | What it does |
| --- | --- |
| Triage Bridge: Ping Copilot | Lists the Copilot models and sends one test prompt |
| Triage Bridge: Ping Claude | Finds Claude Code, checks that it is signed in and sends one test prompt |
| Triage Bridge: Reconnect to App | Dials the app again straight away |
| Triage Bridge: Show Log | Opens the extension's log |
| Triage Bridge: Copy Diagnostics | Copies versions, agents, models and connection state as JSON |

## Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| `triageBridge.serverUrl` | `ws://127.0.0.1:8790/ws/bridge` | Where the app listens |
| `triageBridge.autoConnect` | `true` | Connect when VS Code starts |
| `triageBridge.preferredModelFamily` | empty | Copilot model family to use when the app does not choose one |
| `triageBridge.allowTools` | `true` | Let the app run shell commands and VS Code's tools here. Off keeps the bridge to chat only |
| `triageBridge.claudePath` | empty | The `claude` command to use. Empty uses the copy inside the Claude Code extension, then one installed on this Mac |
| `triageBridge.claudeModels` | empty | More model names to offer for Claude, besides `opus`, `sonnet` and `haiku` |

## Claude

The Claude Code extension's chat panel cannot be driven by another program, so the bridge runs
Claude Code itself (`claude -p`), once per prompt, with the login and settings you already have.

- It uses the copy of Claude Code inside the Claude Code extension, and honours that extension's
  settings `claudeCode.environmentVariables` and `claudeCode.claudeProcessWrapper`.
- Claude Code's own tools are switched off (`--tools ""`). The app's tools are served to it over
  MCP through a Unix socket in a private temporary folder that exists for the length of the run.
  Claude Code reaches the socket through a few lines of relay code it starts as a stdio MCP server
  named `triage`. No network port is opened.
- Every tool call goes to the app, like Copilot's. If Claude Code asks for permission to run
  anything else, the bridge answers no.
- Your own Claude Code settings and your organization's apply. The settings and hooks of the open
  folder do not (`--setting-sources user`).
- An organization can keep the tool server out with a managed MCP configuration, an MCP allowlist
  or `disableSideloadFlags`. The run then fails with `claude_tools_blocked`; chat without tools
  still works.

## Tools

When a prompt in the app is sent with **VS Code tools and shell commands**, the model may ask for:

- `triage_run_command`: one shell command, run by this extension in the folder open in this window
  (your home folder when none is open). No terminal is attached, so a command cannot ask a question.
- any tool registered in VS Code, run through `vscode.lm.invokeTool`. These are written for VS
  Code's own chat view, so some refuse to run from here or show a VS Code confirmation.

The extension does not decide what may run. The app does: read-only tools run straight away,
everything else waits for your approval in the app unless auto-run is on there. The extension runs
tools only for an app that has proved it holds the pairing token.

## How it connects

The app writes a random pairing token to `~/.triage-agent/bridge-token` the first time it starts,
readable only by you. The extension never sends that token. It sends a proof that it holds it, the
app must answer with a proof of its own, and everything after that is encrypted with a key derived
from the token for that one connection. If whatever answers on the app's port cannot prove it holds
the token, the extension hangs up without telling it anything. Nothing listens inside VS Code.

Every prompt uses your Copilot allowance, or your Claude plan or API account, in the same way as a
chat message with that model.
