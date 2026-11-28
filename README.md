# Triage Agent

A standalone macOS app (React + Spring Boot) for triaging OpenShift issues with the AI agents you
already have: GitHub Copilot in VS Code, Claude, and Devin.

**Status: early.** Four things work today. The app can hold a conversation with GitHub Copilot
through a small VS Code extension called **Triage Bridge**. Copilot can look at your OpenShift
clusters by asking the app to run **read-only `oc` commands** with your own login. It can work in
your **repositories**, which the app clones into one workspace folder the first time and finds
there every time after. And it can run **shell commands and VS Code's own tools** on your Mac, each
one approved by you in the app, or automatically with **auto-run**. No database is used yet.

Every tool is on for every prompt and the model picks what it needs. There is nothing to choose
before you send.

```
 Browser page  ──HTTP/WS──▶  Triage Agent app  ◀──WebSocket──  Triage Bridge  ──▶  Copilot
 localhost:8790              127.0.0.1:8790                    (inside VS Code)    (vscode.lm)
```

The extension dials out to the app, so nothing listens inside VS Code. The app owns the tools
Copilot may call, decides which commands run, and can ask a run to end in a small JSON answer
(diagnosis plus confidence).

This route reaches Copilot's models, not Copilot's agent mode, so the model has no terminal of its
own. Everything it can do is a tool the app offers, and every tool call passes through the app
before anything runs. That is deliberate: the app can show, limit, ask about and log every command.

## Try it on a Mac

You need Java 21 or later and VS Code with GitHub Copilot Chat signed in. Nothing has to be built
or downloaded: the app and the extension are committed in `prebuilt/`.

```bash
git clone https://github.com/gonzalomunoz1024/triage-agent.git
cd triage-agent
./scripts/run.sh                                              # opens http://localhost:8790
code --install-extension prebuilt/triage-bridge-0.0.3.vsix    # then reload VS Code
```

If the `code` command is not on your path, open the Extensions view in VS Code, choose the `…`
menu, then **Install from VSIX…** and pick `prebuilt/triage-bridge-0.0.3.vsix`.

Then, in VS Code, open the Command Palette and run **Triage Bridge: Ping Copilot**. Choose
**Allow** when VS Code asks whether Triage Bridge may use Copilot's language models.

## Looking at a cluster

Log in the way you always do, in Terminal (`oc login …`). The **Clusters** panel lists your logins
and shows which ones still work. Then ask about a cluster, or click the **Check my project with
oc** sample, and send. The model calls `run_oc` by itself. Each command it runs appears in the
answer with its output, and none of them waits for approval, because none can change anything.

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

## Repositories

The app keeps the repositories it works on in one folder, `~/triage-workspace`, one sub-folder per
repository. It does not matter which folder VS Code has open, or whether that folder is a git
repository.

- **Name a repository in a prompt** and the model calls `use_repo`. If the repository is already
  in the workspace it is used as it is, after a fetch. If it is not, it is cloned. Either way the
  model gets the folder back and works there.
- **Or add one yourself** in the **Repositories** panel: paste a clone URL, or type `owner/name`.
  The panel lists what is in the workspace, with branch, last commit, uncommitted changes and how
  far behind the remote it is. **Update** fetches and fast-forwards one repository.
- A repository can be named by its clone URL (`https://…` or `git@host:owner/name.git`), by
  `owner/name`, or, once it is in the workspace, by its folder name alone.
- `owner/name` is cloned from the server most of your workspace already comes from, and from
  `https://github.com` while it is empty. Set `TRIAGE_WORKSPACE_GIT_BASE` (for example
  `git@github.example.com`) to say where it should come from.
- Shell commands start in the workspace folder. A command that names a repository's folder as its
  `cwd` runs inside that repository.

What it will and will not do:

- git runs with your own login: the keychain helper, your ssh agent. The app holds no credentials
  and refuses a URL that has a user name or password in it. git can never stop to ask a question;
  a missing login fails at once with a message that says what to run in Terminal.
- **Nothing is overwritten or deleted.** A folder that holds a different repository, or something
  that is not a repository, is left alone and reported. A branch is only switched when no tracked
  file has uncommitted changes. Updating is a fast-forward, which git refuses when it would touch a
  file you changed. A clone lands in the workspace only when it is complete.
- **Cloning from a server the workspace has never used asks you first, even with auto-run on.**
  The server could be anyone's, and a URL can carry data out. Servers your workspace already has
  repositories from, `github.com`, and the ones in `TRIAGE_WORKSPACE_TRUSTED_HOSTS` do not ask.
  Adding a repository in the panel never asks, because you asked.
- Submodules are not cloned.

To keep the workspace somewhere else, set `TRIAGE_WORKSPACE_DIR` before starting the app, or pass
`--triage.workspace.dir=/some/folder` to `run.sh`.

## Shell commands and VS Code's own tools

Ask for something that needs the command line, or click the **Look at a repository** sample. The
model can call:

- `triage_run_command`, which Triage Bridge runs itself: one shell command, with your normal
  `PATH`. It starts in the workspace folder (see [Repositories](#repositories)) unless the model
  names another. Each call is a new shell. A command gets no input, 60 seconds by default (10
  minutes at most) and a size limit on its output.
- The tools registered in VS Code: Copilot's file, search and terminal tools, and tools from other
  extensions and MCP servers.

**Show the tools** under the prompt lists every tool, grouped by who runs it, and says which run
without asking. All of them are on. Switch one off there if the model keeps reaching for something
you do not want; the page remembers what you switched off. One prompt can carry 120 tools, which is
as many as Copilot's models accept. When there are more, the app's own tools, the command tool and
VS Code's read-only tools go first.

**Approvals.** Tools that only read (read a file, search, list) run straight away. Every other call
stops and shows **Approve** and **Deny** in the answer. Nothing runs while it waits, and the tab
title shows that an approval is needed. No answer in 30 minutes counts as a denial.

**Auto-run.** The **Auto-run** switch approves those calls for you. It is off until you switch it
on, and the page remembers your choice. Even with auto-run on, a command still waits for you when
it looks like it:

- deletes files or discards local changes (`rm`, `git clean`, `git reset --hard`, …)
- pushes or changes something on GitHub (`git push`, `gh pr create`, …)
- may change a cluster or infrastructure: any `oc` or `kubectl` verb that is not read-only, `helm
  upgrade`, `terraform apply`, …
- needs administrator rights, downloads and runs code, or stops processes
- sends data out (`curl -d`, `scp`, …) or reads credentials (`~/.ssh`, kubeconfig, `.env`,
  `oc whoami -t`, secret values)

That list is pattern matching on the command line. It is a seat belt for auto-run, not a sandbox:
a command it does not recognise counts as an ordinary one. The rules live in
`backend/src/main/java/com/triage/agent/bridge/domain/VsCodeToolPolicy.java`.

Things to know:

- VS Code's tools are written for its own chat view. Called from here, some refuse to run and some
  ask for confirmation in a VS Code dialog. What they answer is shown in the app.
  `triage_run_command` does not depend on any of that.
- Output passes the same redactor as `oc` output before the model sees it.
- The VS Code setting `triageBridge.allowTools` switches all of this off in the extension.
- Every approval, denial and auto-approval is written to the app's log.

## Triage with Devin

Pick **Devin** at the top of the page to send a triage to Devin through its API. Devin cannot reach
your Mac or your clusters, so the app gathers the cluster evidence with your read-only oc login,
fetches and uploads any repository Devin cannot see (usually the `-cd` repository), lets you review it
all before anything leaves your Mac, and starts the session with your playbook or one it generates
from the repositories.

It mirrors the Copilot path: the same Repositories and Clusters panels, a **Devin checks** card, and
the same approve-first rule. When Devin needs more from the cluster it asks for read-only `oc`
commands, and they run here once you approve (or by themselves inside the triage's namespace, if you
allow that; never for production). If your connection to Devin refuses file uploads, the evidence is
sent as messages instead. Setup, what is sent, what never leaves your Mac, and a stand-in Devin for
trying it: [docs/DEVIN.md](docs/DEVIN.md).

## The checks

The page keeps score in the panel on the right. A check is only recorded when it passes with the
real extension, never with the fake bridge.

| Check | How to pass it |
| --- | --- |
| Extension installed and connected | Install the `.vsix` and reload VS Code. The status bar shows **Triage Bridge** |
| Copilot models visible | Run **Triage Bridge: Ping Copilot** and choose **Allow** |
| Prompt round trip | Send the **Say hello** sample and watch the answer stream in |
| Structured answer | Send the **Structured diagnosis** sample. A parsed answer with a confidence bar appears |
| Tool call (optional) | Send a prompt that needs a tool, such as one of the last two samples. Copilot calls it and uses what comes back |
| Real oc command (optional) | Send the **Check my project with oc** sample. Copilot runs at least one `oc` command that succeeds |
| Repository workspace (optional) | Send the **Look at a repository** sample. Copilot lists the workspace, or gets a repository cloned or reused |
| Command on this Mac (optional) | Ask for something that needs a shell command, such as the last commits of a repository, and approve it. It runs and its output comes back |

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
| `GET /v1/toolsets` | The sets of tools the app can offer to the model. `all` holds every tool and is what the page sends; `oc`, `repos`, `sample` and `vscode` (while a window offers tools) are its parts |
| `GET /v1/clusters` | Your `oc` logins. Add `?check=true` to test each login |
| `GET /v1/workspace` | The workspace folder and the repositories in it |
| `POST /v1/workspace/repos` | Clone a repository into the workspace, or reuse it. Body: `repo`, optional `branch`, `update` |
| `POST /v1/prompts` | Start a run. Body: `prompt`, optional `modelId`, `structured`, `toolset`, `autoRun`, `tools` (names to offer, for `all` and `vscode`) |
| `POST /v1/prompts/{id}/cancel` | Stop a run |
| `POST /v1/prompts/{id}/approvals/{callId}` | Answer an approval request. Body: `approve` |
| `WS /ws/prompts/{id}` | The run's events: `chunk`, `tool_call`, `approval_requested`, `approval_resolved`, `tool_result`, `parsed`, `parse_error`, `done`, `error` |
| `WS /ws/bridge` | Where the extension connects. Protocol in `triage-bridge/src/protocol.ts` |
| `/v1/devin/...` | The Devin flow; listed in [docs/DEVIN.md](docs/DEVIN.md#endpoints) |

## Security

- The app listens on `127.0.0.1` only and rejects requests whose `Host` or `Origin` is not loopback.
- The first start writes a random pairing token to `~/.triage-agent/bridge-token`, readable only
  by you. The token itself never travels. The extension proves it holds it, the app proves the same
  back, and every message after that is encrypted with a key only those two can work out
  (AES-256-GCM, a fresh key for every connection). A program that listens on port 8790 in the app's
  place, or relays in the middle, learns nothing and can run nothing.
- Triage Bridge up to 0.0.2 sent the token itself when it connected. Those versions can still chat
  but are given no tool work, and the page asks you to update. If other people have accounts on
  your Mac, delete `~/.triage-agent/bridge-token` and restart the app once after updating, which
  makes a new token.
- `/ws/bridge` refuses any request that carries an `Origin` header, so a web page cannot pose as
  the extension.
- Cluster access through the `oc` toolset is read-only and goes through an allowlist. See
  [Looking at a cluster](#looking-at-a-cluster).
- Shell commands and VS Code's tools run only after your approval or under auto-run. See
  [Shell commands and VS Code's own tools](#shell-commands-and-vs-codes-own-tools).
- Repositories are cloned with your own git login, into the workspace folder only, and never over
  something that is already there. A clone from a server the workspace has not used before waits
  for you. See [Repositories](#repositories).
- The cluster list sent to the page and to the model holds context names, never tokens.

## Development

```bash
./scripts/build.sh           # tests and builds everything, refreshes prebuilt/
node scripts/e2e.mjs         # starts the jar and drives it with the fake bridge, a fake oc and a local git repository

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

Settings (`--name=value` after `run.sh`, or an environment variable such as
`TRIAGE_WORKSPACE_DIR`): `triage.oc.path` (which `oc` to run; found on the `PATH` when empty),
`triage.oc.timeout-seconds` (30), `triage.oc.max-output-chars` (20000), `triage.workspace.dir`
(`~/triage-workspace`), `triage.workspace.git-base` (where `owner/name` is cloned from),
`triage.workspace.trusted-hosts` (`github.com`), `triage.workspace.git-path`,
`triage.workspace.clone-timeout-seconds` (900), `triage.workspace.fetch-timeout-seconds` (120).

Port 8790 was chosen so the app can run next to Atlas. Use `./scripts/run.sh --server.port=8791`
to change it, and set `triageBridge.serverUrl` in VS Code to match.
