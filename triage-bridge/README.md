# Triage Bridge

A small VS Code extension that lets the Triage Agent app on this Mac use the GitHub Copilot models
you already have in VS Code. It uses VS Code's official Language Model API and talks only to the
app on `127.0.0.1`.

## Install

```bash
code --install-extension triage-bridge-0.0.1.vsix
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

## How it connects

The app writes a random pairing token to `~/.triage-agent/bridge-token` the first time it starts.
The extension reads that file and presents the token when it connects, so only a process running
as you can act as the bridge. Nothing listens inside VS Code.

Every prompt uses your Copilot allowance in the same way as a chat message with that model.
