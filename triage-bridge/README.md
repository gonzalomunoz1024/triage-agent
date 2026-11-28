# Triage Bridge

A small VS Code extension that lets the Triage Agent app on this Mac use the GitHub Copilot models
you already have in VS Code, and run tools here when the app asks. It uses VS Code's official
Language Model API and talks only to the app on `127.0.0.1`.

## Install

```bash
code --install-extension triage-bridge-0.0.3.vsix
```

Reload VS Code. A **Triage Bridge** item appears in the status bar (bottom right).

## First use

1. Open the Command Palette and run **Triage Bridge: Ping Copilot**.
2. VS Code asks whether Triage Bridge may use Copilot's language models. Choose **Allow**.
3. A notification shows Copilot's answer and how many models are available.

After that, the Triage Agent app can send prompts whenever VS Code is open.

## Commands

| Command | What it does |
| --- | --- |
| Triage Bridge: Ping Copilot | Lists the Copilot models and sends one test prompt |
| Triage Bridge: Reconnect to App | Dials the app again straight away |
| Triage Bridge: Show Log | Opens the extension's log |
| Triage Bridge: Copy Diagnostics | Copies versions, models and connection state as JSON |

## Settings

| Setting | Default | Meaning |
| --- | --- | --- |
| `triageBridge.serverUrl` | `ws://127.0.0.1:8790/ws/bridge` | Where the app listens |
| `triageBridge.autoConnect` | `true` | Connect when VS Code starts |
| `triageBridge.preferredModelFamily` | empty | Model family to use when the app does not choose one |
| `triageBridge.allowTools` | `true` | Let the app run shell commands and VS Code's tools here. Off keeps the bridge to chat only |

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

Every prompt uses your Copilot allowance in the same way as a chat message with that model.
