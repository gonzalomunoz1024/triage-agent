# Changelog

## 0.0.5

- A prompt can carry on a session. The app sends what was said before (the messages, the model's
  replies, and every tool call with its result) and Copilot is given it as a conversation, so a
  follow-up is answered by a model that still knows what it read. Claude continues its own
  conversation, as before.
- A conversation that grows past what the model can read, during one long investigation or over
  many prompts, is cut down before each request: old tool output is shortened, then dropped, then
  the oldest rounds are left out. What you said and the newest messages are always kept.
- Works with an app from before this version (it sends no history), and the app works with an
  extension from before this version (it writes the session into the prompt as text instead).

## 0.0.4

- Claude is a second agent next to Copilot. The app chooses per prompt. Claude is reached by running
  Claude Code in its scripted mode (`claude -p`), using the copy inside the Claude Code extension
  and the login you already have. Its own tools are off; the app's tools are served to it over MCP
  through a private Unix socket for the length of the run, and every call goes to the app.
- New command **Triage Bridge: Ping Claude**. New settings `triageBridge.claudePath` and
  `triageBridge.claudeModels`.
- Agents are now one interface (`AgentGateway`) with a gateway each. The connection, pairing, tool
  calls, cancelling and the tool round budget are shared, and the extension tells the app which
  agents it has and where each stands.
- Tells the app that a quiet run is still at work, so a model that thinks for a long time is not
  taken for a hung one.
- Works with an app from before this version (it only sees Copilot), and the app works with an
  extension from before this version (Claude is shown as needing the update).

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
