# Triage Agent

A standalone macOS app (React + Spring Boot) for triaging OpenShift issues with the AI agents you
already have: GitHub Copilot in VS Code, Claude, and Devin.

**Status: early.** Two things work today. The app can hold a conversation with GitHub Copilot
through a small VS Code extension called **Triage Bridge**, and Copilot can look at your OpenShift
clusters by asking the app to run **read-only `oc` commands** with your own login. No repository
and no database is touched yet.

```
 Browser page  ──HTTP/WS──▶  Triage Agent app  ◀──WebSocket──  Triage Bridge  ──▶  Copilot
 localhost:8790              127.0.0.1:8790                    (inside VS Code)    (vscode.lm)
```

The extension dials out to the app, so nothing listens inside VS Code. The app owns the tools
Copilot may call, decides which commands run, and can ask a run to end in a small JSON answer
(diagnosis plus confidence).

This route reaches Copilot's models, not Copilot's agent mode, so the model has no terminal of its
own. Everything it can do is a tool the app offers. That is deliberate: the app can show, limit and
log every command.

## Try it on a Mac

You need Java 21 or later and VS Code with GitHub Copilot Chat signed in. Nothing has to be built
or downloaded: the app and the extension are committed in `prebuilt/`.

```bash
git clone https://github.com/gonzalomunoz1024/triage-agent.git
cd triage-agent
./scripts/run.sh                                              # opens http://localhost:8790
code --install-extension prebuilt/triage-bridge-0.0.2.vsix    # then reload VS Code
```

If the `code` command is not on your path, open the Extensions view in VS Code, choose the `…`
menu, then **Install from VSIX…** and pick `prebuilt/triage-bridge-0.0.2.vsix`.

Then, in VS Code, open the Command Palette and run **Triage Bridge: Ping Copilot**. Choose
**Allow** when VS Code asks whether Triage Bridge may use Copilot's language models.

## Looking at a cluster

Log in the way you always do, in Terminal (`oc login …`). The **Clusters** panel lists your logins
and shows which ones still work. Then choose **OpenShift CLI, read-only** under **Tools**, or click
the **Check my project with oc** sample, and send a prompt. Each command the model runs appears in
the answer with its output.

What the model can and cannot do with `oc`:

- **Allowed:** `get`, `describe`, `logs`, `events`, `status`, `top`, `adm top`, `rollout status`,
  `rollout history`, `auth can-i`, `api-resources`, `api-versions`, `explain`, `version`, `whoami`,
  `projects`, `config get-contexts`, `config current-context`.
- **Refused, and shown as blocked:** anything that changes a cluster (`delete`, `apply`, `patch`,
  `scale`, `rollout restart`, …), anything that opens a shell or a tunnel (`exec`, `rsh`, `debug`,
  `port-forward`), anything that streams (`-w`, `-f`), any flag that is not on the allowlist, and
  reading secret values (`get secret -o yaml`, tokens, `config view`).
- Commands run without a shell, with no input, a 30 second limit and a size limit. Output passes a
  redactor that masks tokens, keys and passwords before the model sees it. The redactor is a safety
  net, not a guarantee: logs can contain anything an application prints.
- The app never reads or stores your token. It runs `oc`, and `oc` reads your kubeconfig.
- Every command, allowed or blocked, is written to the app's log.

The rules live in `backend/src/main/java/com/triage/agent/cluster/domain/OcPolicy.java`.

To try this with no cluster, start the app with the stand-in CLI. It pretends to have one working
login and one expired login:

```bash
./scripts/run.sh --triage.oc.path="$PWD/scripts/fake-oc.sh"
```

## The checks

The page keeps score in the panel on the right. A check is only recorded when it passes with the
real extension, never with the fake bridge.

| Check | How to pass it |
| --- | --- |
| Extension installed and connected | Install the `.vsix` and reload VS Code. The status bar shows **Triage Bridge** |
| Copilot models visible | Run **Triage Bridge: Ping Copilot** and choose **Allow** |
| Prompt round trip | Send the **Say hello** sample and watch the answer stream in |
| Structured answer | Send the **Structured diagnosis** sample. A parsed answer with a confidence bar appears |
| Tool call (optional) | Send the **Use the log tool** sample. Copilot asks for `get_pod_logs` and the app answers with sample data |
| Real oc command (optional) | Send the **Check my project with oc** sample. Copilot runs at least one `oc` command that succeeds |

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
| `too_many_tool_rounds` | The model kept calling tools after being told its limit was used up |

## Layout

```
frontend/        React 19 + Vite + TypeScript + Tailwind v4, one page
backend/         Java 21 + Spring Boot WebFlux, hexagonal slices under com.triage.agent
triage-bridge/   the VS Code extension (TypeScript, bundled with esbuild)
scripts/         build.sh, run.sh, e2e.mjs, fake-oc.sh
prebuilt/        the built jar and .vsix, committed for machines that cannot reach Maven or npm
```

### App endpoints

| Endpoint | Purpose |
| --- | --- |
| `GET /v1/bridge/status` | Whether VS Code is connected, its versions and the model list |
| `GET /v1/toolsets` | The sets of tools the app can offer to the model: `oc` and `sample` |
| `GET /v1/clusters` | Your `oc` logins. Add `?check=true` to test each login |
| `POST /v1/prompts` | Start a run. Body: `prompt`, optional `modelId`, `structured`, `toolset` |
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
- Cluster access is read-only and goes through an allowlist. See [Looking at a cluster](#looking-at-a-cluster).
- The cluster list sent to the page and to the model holds context names, never tokens.

## Development

```bash
./scripts/build.sh           # tests and builds everything, refreshes prebuilt/
node scripts/e2e.mjs         # starts the jar and drives it with the fake bridge and a fake oc

cd backend && ./mvnw -s .mvn/settings-public.xml test
cd triage-bridge && npm test             # extension against a mocked VS Code API
cd frontend && npm run dev               # page on :3000, proxied to the app on :8790
```

To work on the page without VS Code, run the app and then the fake bridge. It behaves like the
extension but answers with canned text, and the page marks everything as test mode:

```bash
./scripts/run.sh --triage.oc.path="$PWD/scripts/fake-oc.sh"
cd triage-bridge && npm run build && npm run fake
```

Settings (`--name=value` after `run.sh`): `triage.oc.path` (which `oc` to run; found on the `PATH`
when empty), `triage.oc.timeout-seconds` (30), `triage.oc.max-output-chars` (20000).

Port 8790 was chosen so the app can run next to Atlas. Use `./scripts/run.sh --server.port=8791`
to change it, and set `triageBridge.serverUrl` in VS Code to match.
