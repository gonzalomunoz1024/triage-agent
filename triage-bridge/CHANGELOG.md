# Changelog

## 0.0.2

- The app can set how many rounds of tool calls a request may use (up to 50). When the rounds
  run out, the model is told to answer from what it has instead of the request failing.
- Reports the names of the tools registered in VS Code, so the app can show what a model could
  be offered later. Nothing is invoked.

## 0.0.1

- First build for the Phase 0 check: connect to the Triage Agent app, list Copilot models,
  relay a prompt (with optional tool calls) and stream the answer back.
