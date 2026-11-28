# Changelog

## 0.0.3

- Runs tools for the app: shell commands (`triage_run_command`) and the tools registered in VS Code,
  through `vscode.lm.invokeTool`. The app decides whether a call may run: read-only tools run straight
  away, everything else waits for approval in the app unless auto-run is on.
- Tells the app which tools this window offers, and again when the list changes.
- Safer pairing (protocol 2). The pairing token is no longer sent when connecting. The extension
  sends a proof, the app must prove itself back, and every message is then encrypted with a key for
  that connection. Earlier versions sent the token to whatever listened on the app's port. Needs
  the app from the same build.
- New setting `triageBridge.allowTools` (on by default). Off keeps Triage Bridge to chat only.
- A tool call now waits up to 45 minutes for the app, so an approval can take a while.

## 0.0.2

- The app can set how many rounds of tool calls a request may use (up to 50). When the rounds
  run out, the model is told to answer from what it has instead of the request failing.
- Reports the names of the tools registered in VS Code, so the app can show what a model could
  be offered later. Nothing is invoked.

## 0.0.1

- First build for the Phase 0 check: connect to the Triage Agent app, list Copilot models,
  relay a prompt (with optional tool calls) and stream the answer back.
