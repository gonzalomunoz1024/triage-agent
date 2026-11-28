# Triage Agent

A standalone macOS app (React + Spring Boot) for triaging OpenShift issues with the AI agents you
already have: GitHub Copilot in VS Code, Claude, and Devin.

**Status: Phase 0.** This repository currently proves one thing: the app can hold a conversation
with GitHub Copilot through a small VS Code extension called **Triage Bridge**. No cluster, no
repository and no database is touched yet.

```
 Browser page  ──HTTP/WS──▶  Triage Agent app  ◀──WebSocket──  Triage Bridge  ──▶  Copilot
 localhost:8790              127.0.0.1:8790                    (inside VS Code)    (vscode.lm)
```

The extension dials out to the app, so nothing listens inside VS Code. The app owns the tools
Copilot may call and asks every run to end in a small JSON answer (diagnosis plus confidence).

## Try it on a Mac

You need Java 21 or later and VS Code with GitHub Copilot Chat signed in. Nothing has to be built
or downloaded: the app and the extension are committed in `prebuilt/`.

```bash
git clone https://github.com/gonzalomunoz1024/triage-agent.git
cd triage-agent
./scripts/run.sh                                              # opens http://localhost:8790
code --install-extension prebuilt/triage-bridge-0.0.1.vsix    # then reload VS Code
```

If the `code` command is not on your path, open the Extensions view in VS Code, choose the `…`
menu, then **Install from VSIX…** and pick `prebuilt/triage-bridge-0.0.1.vsix`.

Then, in VS Code, open the Command Palette and run **Triage Bridge: Ping Copilot**. Choose
**Allow** when VS Code asks whether Triage Bridge may use Copilot's language models.

## The Phase 0 checks

The page keeps score in the panel on the right. A check is only recorded when it passes with the
real extension, never with the fake bridge.

| Check | How to pass it |
| --- | --- |
| Extension installed and connected | Install the `.vsix` and reload VS Code. The status bar shows **Triage Bridge** |
| Copilot models visible | Run **Triage Bridge: Ping Copilot** and choose **Allow** |
| Prompt round trip | Send the **Say hello** sample and watch the answer stream in |
| Structured answer | Send the **Structured diagnosis** sample. A parsed answer with a confidence bar appears |
| Tool call (optional) | Send the **Use the log tool** sample. Copilot asks for `get_pod_logs` and the app answers with sample data |

If a check fails, the **Bridge details** panel and the command **Triage Bridge: Copy Diagnostics**
show what the extension can see: VS Code version, whether the Language Model API exists, whether
Copilot Chat is installed, and which models are offered. The error code on a failed run says which
wall was hit:

| Code | Meaning |
| --- | --- |
| `no_permission` | Consent was not given yet. Run **Triage Bridge: Ping Copilot** and choose **Allow** |
| `no_models` | Copilot offers no models to extensions. Check sign-in, licence and organisation policy |
| `blocked` | Copilot refused the request (quota or content policy) |
| `lm_api_missing` | VS Code is older than 1.95 or the API is disabled |
| `tools_unsupported` | Chat works but tool calling is not available in this VS Code |
| `bridge_offline` | VS Code is closed or the extension is not connected |

## Layout

```
frontend/        React 19 + Vite + TypeScript + Tailwind v4, one page
backend/         Java 21 + Spring Boot WebFlux, hexagonal slices under com.triage.agent
triage-bridge/   the VS Code extension (TypeScript, bundled with esbuild)
scripts/         build.sh, run.sh, e2e.mjs
prebuilt/        the built jar and .vsix, committed for machines that cannot reach Maven or npm
```

### App endpoints

| Endpoint | Purpose |
| --- | --- |
| `GET /v1/bridge/status` | Whether VS Code is connected, its versions and the model list |
| `GET /v1/tools` | The tools the app can offer to the model |
| `POST /v1/prompts` | Start a run. Body: `prompt`, optional `modelId`, `structured`, `offerTools` |
| `POST /v1/prompts/{id}/cancel` | Stop a run |
| `WS /ws/prompts/{id}` | The run's events: `chunk`, `tool_call`, `tool_result`, `parsed`, `parse_error`, `done`, `error` |
| `WS /ws/bridge` | Where the extension connects. Protocol in `triage-bridge/src/protocol.ts` |

## Security

- The app listens on `127.0.0.1` only and rejects requests whose `Host` or `Origin` is not loopback.
- The first start writes a random pairing token to `~/.triage-agent/bridge-token`, readable only
  by you. The extension must present it to connect, so only a process running as you can act as
  the bridge.
- `/ws/bridge` refuses any request that carries an `Origin` header, so a web page cannot pose as
  the extension.
- The only tool in Phase 0 returns labelled sample data. No cluster is contacted.

## Development

```bash
./scripts/build.sh           # tests and builds everything, refreshes prebuilt/
node scripts/e2e.mjs         # starts the jar and drives it with the fake bridge

cd backend && ./mvnw -s .mvn/settings-public.xml test
cd triage-bridge && npm test             # extension against a mocked VS Code API
cd frontend && npm run dev               # page on :3000, proxied to the app on :8790
```

To work on the page without VS Code, run the app and then the fake bridge. It behaves like the
extension but answers with canned text, and the page marks everything as test mode:

```bash
./scripts/run.sh
cd triage-bridge && npm run build && npm run fake
```

Port 8790 was chosen so the app can run next to Atlas. Use `./scripts/run.sh --server.port=8791`
to change it, and set `triageBridge.serverUrl` in VS Code to match.
