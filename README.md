# Triage Agent

A standalone macOS app (React + Spring Boot) for triaging OpenShift issues with the AI agents you
already have: GitHub Copilot in VS Code, Claude, and Devin.

**Status: early.** Eight things work today. The app can hold a conversation with **GitHub Copilot**
or with **Claude**, both through a small VS Code extension called **Triage Bridge**. Whichever
answers can look at your OpenShift clusters by asking the app to run **read-only `oc` commands**
with your own login. It can work in your **repositories**, which the app clones into one workspace
folder the first time and finds there every time after. It can run **shell commands and VS
Code's own tools** on your Mac, each one approved by you in the app, or automatically with
**auto-run**. And a conversation is a **session**: it carries on from message to message, the
model can ask you a question, and an investigation ends in a findings report with the cause, the
file and line, the evidence and a confidence. And the start page is one **prompt box**, where you
pick the agent, the repositories, the clusters and the skills a session works with. And the app
can **watch a namespace**: it looks at its pods, events and logs every half minute and turns what
goes wrong into signals, each of which starts a session with one press. No database is used yet.

There is one page for every agent. On the left is a sidebar with **New session**, **Monitoring**
and every session there is. The home page is the prompt box and nothing else. Sending opens the session as a
chat: your message on the right, the agent's reply as text, the work in between folded into lines
such as *Worked for 6 s* that open, and the same box docked at the bottom to carry on. Who answers
is one menu in the box: **Copilot**, **Claude**, or **Devin**. An agent is a choice on the prompt,
not a place in the app. Every tool is on for every prompt and the model picks what it needs.

```
                                                                               ┌─▶  Copilot  (vscode.lm)
 Browser page  ──HTTP/WS──▶  Triage Agent app  ◀──WebSocket──  Triage Bridge ──┤
 localhost:8790              127.0.0.1:8790                    (inside VS Code) └─▶  Claude   (Claude Code)
```

The extension dials out to the app, so nothing listens inside VS Code. The app owns the tools the
agent may call, decides which commands run, and can ask a run to end in a small JSON answer
(diagnosis plus confidence).

Neither route hands the agent a terminal of its own. Copilot is reached as a model, not through its
agent mode, and Claude Code runs with its own tools switched off. Everything either can do is a
tool the app offers, and every tool call passes through the app before anything runs. That is
deliberate: the app can show, limit, ask about and log every command, the same way for both.

## Try it on a Mac

You need Java 21 or later and VS Code with GitHub Copilot Chat signed in, or the Claude Code
extension signed in, or both. Nothing has to be built or downloaded: the app and the extension are
committed in `prebuilt/`.

```bash
git clone https://github.com/gonzalomunoz1024/triage-agent.git
cd triage-agent
./scripts/run.sh                                              # opens http://localhost:8790
code --install-extension prebuilt/triage-bridge-0.0.6.vsix    # then reload VS Code
```

If the `code` command is not on your path, open the Extensions view in VS Code, choose the `…`
menu, then **Install from VSIX…** and pick `prebuilt/triage-bridge-0.0.6.vsix`.

Then, in VS Code, open the Command Palette and run **Triage Bridge: Ping Copilot**. Choose
**Allow** when VS Code asks whether Triage Bridge may use Copilot's language models. For Claude,
run **Triage Bridge: Ping Claude**; see [Claude](#claude).

## The prompt box

The start page is one box. Type what is wrong and send, or first say what the session is about
with the buttons at its lower left, and who should answer with the agent menu at its lower right.
What you pick shows as chips at the top of the box.

- **Agent.** Copilot and Claude answer through VS Code; Devin answers from its own machines,
  through its API. Under the agents the menu lists the chosen agent's models, or Devin's modes.
  A dot says whether each can take a prompt now, and a number says how many of its sessions wait
  for you.

- **Repositories.** Pick one or more from the workspace, search them, or add one by pasting a
  clone URL or typing `owner/name`. Each picked repository shows its branch; click the branch to
  choose another. Picking a repository or a branch fetches it and fast-forwards it, so a session
  starts on the latest code, and the box waits for that before it sends. If git could not do it
  (uncommitted changes in the way, no network, no login), the box says so in words and the session
  reads the repository as it is on disk. See [Repositories](#repositories).
- **Clusters.** Pick from the clusters `oc` is logged in to. A login that has run out has a **Log
  in again** button. **Add cluster** takes the cluster's API address and signs you in through your
  browser, or takes a pasted `oc login …` line. The model is told to look at the picked clusters
  and no others. See [Looking at a cluster](#looking-at-a-cluster).
- **Skills.** A skill is a written way of doing a job, such as *Triage an OpenShift issue*. Type
  `!` in the box and a few letters, then Enter, or use the button. Up to five go with one message.

Repositories and clusters belong to the session: every later message in it keeps them. A skill
belongs to the one message it is attached to. At the lower right are the agent, the **Auto-run**
switch, **Options** and Send. Enter sends, Shift+Enter makes a new line.

The Send arrow is grey while a message cannot go yet: nothing is typed, git is still updating a
picked repository, or the agent is not connected. It can still be clicked. A click on it, or
Enter, says in the box what is missing and puts the cursor there.

**Options** holds what only the chosen agent needs. For Copilot and Claude that is the JSON answer
and which tools are offered. For Devin it is where the app collects evidence (an environment read
from a picked deploy repository, or a namespace), how each picked repository reaches Devin, the
playbook, and whether you see the evidence before it is sent.

Your picks are remembered by the browser for the next session. The same box sits under an open
session as the reply box; there it carries skills and pictures, and for Copilot and Claude the
agent and auto-run.

### Pictures

Drop pictures anywhere on the page, paste them into the box, or use the picture button. It works
at home and in a reply, with every agent. One message takes up to ten of them, each up to 10 MB:
PNG, JPEG, GIF or WebP.

- **Copilot and Claude.** The pictures are saved in the triage folder, under
  `~/triage-workspace/uploads/`. A picture keeps the name its file had, in small letters and
  dashes: `Login Error.png` becomes `uploads/login-error.png`. A pasted picture, which has no name
  of its own, is named after the time it came, and a second picture of the same name gets a
  number. That path is shown under the picture in the chat and is told to the agent with your
  message, so both of you can refer to the picture by it later.
- The model is also shown the pictures themselves when it takes pictures: Copilot through VS
  Code's Language Model API, Claude through Claude Code. When a model cannot be shown one (an
  older VS Code or Claude Code, a model without vision, a picture too large), it is told so and
  asked to say that plainly, not to guess what the picture shows. A large picture is scaled down
  in the page to 2048 px on its longest side before it is sent, which is about what a model takes
  anyway. Showing pictures to the model needs Triage Bridge 0.0.6; with an older one they are
  still saved and the agent is still told where.
- **Devin.** The pictures are uploaded to Devin as they are, and go with the session or with the
  message as attachments. Devin gets them as `screenshot-1.png`, `screenshot-2.png` and so on, in
  the order you sent them, and that name is what the chat shows under each picture. When your
  connection to Devin refuses a picture for its size, a smaller copy is sent instead and the
  chat says so.

The app never deletes anything from `uploads/`. It is your folder: remove what you no longer need.

### Skills

A skill is a Markdown file. The app reads them from three places, and a later one replaces an
earlier one of the same name:

| Where | What |
| --- | --- |
| Built in | *Triage an OpenShift issue*, *Reproduce an issue*, *What changed*. They are in `backend/src/main/resources/skills/` |
| A repository in the workspace | Every `skills/` or `.triage/skills/` folder of a repository in the workspace. This is how a team shares skills: keep them in a repository and add it once |
| Your own | `~/.triage-agent/skills`. Set `TRIAGE_SKILLS_DIR` to keep them somewhere else |

A skill is `<name>.md`, or a folder `<name>/SKILL.md`. The file can start with a few lines that
name it; without them the file name is used:

```markdown
---
name: Restart storm
description: Find why a deployment keeps restarting
---

1. List the pods and their restart counts.
2. Read the previous container's log of the pod that restarts most.
3. …
```

The text of an attached skill is put in front of your message, so it works the same with every
agent. A file is read again each time the list is opened, so a skill you edit is in effect on the
next message. A `README.md` in a skills folder is not a skill.

### Projects

A project is a saved set of picks: repositories with their branches, clusters, skills and the agent.
Pick them once, open **Project** at the left of the box's toolbar and choose **Save these picks as a
project**. The next time, choose the project from the same menu and everything is picked in one go,
for Copilot, Claude and Devin alike. Each repository is pulled on the project's branch, and one that
is missing from the workspace is cloned again from where it came from. A cluster with no login on
this Mac is named under the box so you can sign in to it.

The box names the loaded project; a dot beside the name means the picks differ from it, and the menu
then offers **Update** or **Save as a new project**. Projects are files in `~/.triage-agent/projects`,
one per project and readable only by you. **Export** writes them all to one JSON file a teammate can
**Import** (credentials in clone URLs are never saved).

## Sessions

A prompt starts a session and opens it. The page shows it as a chat, oldest message first, with
the prompt box docked under it, and what you type there is answered by a model that still has
everything said so far, including every command it ran and what came back. Tool calls between two
things the agent said fold into one line (*Worked for 6 s · 3 steps*); click it to see each call
and its output. A call that waits for your approval is always shown open, and one that failed or
was refused is open until you fold it.

The page is laid out to be read at the browser's normal zoom. What the agent writes keeps to a
column in the middle of the window. What is wide by nature (what a command printed, a diff, a
code block, a table) grows to the right into the free space beside that column, as far as its
longest line needs, and only then scrolls sideways. Nothing in a session scrolls up and down
inside the page: long output is folded to its first lines, and for a command also its last ones,
with a button that shows the rest.
**New session** in the sidebar starts from nothing. The sidebar lists every session, the newest
first, whichever agent it is with, and marks the ones that wait for you.

- **Copilot** is handed the session with each message. A session that has grown past what the
  model can read is cut down first: old command output is shortened, then dropped, then the oldest
  rounds of tool use are left out. Your own messages and the newest ones are always kept. This
  needs Triage Bridge 0.0.5; with an older one the app writes the session into the prompt as text.
- **Claude** continues Claude Code's own conversation. If Claude Code no longer has it, the app
  sends the session written out as text instead.
- You can change agent in the middle of a session. The other one is given what was said.
- Every session is saved on this Mac, so the sidebar still lists it after the page is reloaded or
  the app is restarted, and opening it brings the whole chat back. A session with Copilot or Claude
  is one file in `~/.triage-agent/sessions` that only you can read: what you asked, what you were
  shown and what the model was told. It is written when a prompt starts, when it ends, when the
  agent starts waiting for you, and every few seconds while it works. A session can be carried on
  after a restart. One that was being answered when the app went away is marked **Interrupted**;
  send the message again to carry on.
- Point at a session in the sidebar and click the cross to remove it for good. A session that is
  still answering has to be stopped first. Set `TRIAGE_SESSIONS_SAVE=false` before starting the
  app to keep sessions in memory only.

**How the model is told to work.** A prompt that carries tools comes with a method: read the
evidence, form a theory, check it against the code or the cluster, and end with a report. Three
tools make that concrete:

| Tool | What it does |
| --- | --- |
| `update_plan` | The model's plan, shown as a **Plan** checklist in the chat. It sends the whole plan again as steps are finished, and the checklist ticks in place. Nothing waits for you: the model carries on. The plan is saved with the session |
| `report_findings` | The model's conclusion, shown as a **Findings** card: what is wrong, the root cause, where in the code (`path:line`), the evidence quoted, a fix, a confidence from 0 to 100, and what it could not check |
| `ask_user` | A question for you, with answers to pick from when it is a choice. Answer on the card or in the reply box. The model waits up to 30 minutes; after that it is told to go on with an assumption and to say so |

**A model that stops in the middle.** Models sometimes end a reply with "next I will look at the
logs" and stop there. When a reply after tool use is only a remark, or says what comes next
without doing it, the app tells the model to carry on, and if it stalls again, to finish with a
report. The page draws a line where that happened. A model that had in fact answered says so with
one word, which is never shown. A long written answer, a report, or a plain reply to a plain
question is left as it is. A very long tool output keeps its start and its end; the middle is cut
before the model sees it.

The rules are in `backend/src/main/java/com/triage/agent/bridge/application/BridgeUseCase.java`,
and what the model is told in `SessionToolbeltAdapter.java` next to it.

If something in a session cannot be drawn (a step, a plan, a report), that one thing says so in
its place, with the error to copy, and everything around it stays: the page does not go white.
The left navigation has the sessions newest first, a search for them, and `⇧⌘O` for a new one.

### The work pane

A session with Copilot or Claude has a **Work** button at the top right. It opens a pane beside
the chat, and the chat stays where it was. The number on the button is how many files are changed
in the session's repositories. The pane has three tabs:

- **Changes** is what is different in those repositories right now, compared with their last
  commit: each changed file, how many lines it gained and lost, and the lines themselves. The
  repositories are the ones picked for the session and any other one in the workspace the agent
  changed a file in. Git is asked when the pane opens, a moment after each thing the agent does,
  and with the refresh button, so a change you made yourself in an editor is there too. Asking
  changes nothing: nothing is staged, and git takes no lock.
- **Commands** is every command the agent ran in the session, in order, with what it printed and
  how it ended.
- **Files** is every file the agent read, edited or wrote, the one touched last first, with what
  was done to it.

The pane opens the way you left it, on the tab you left it on. In a window too narrow for the
chat and the pane side by side, the pane lies over the chat and **Back to the chat** closes it.
Escape closes it too. A session with Devin has no pane yet: Devin works on its own machine, not
in the workspace folder.

### A pull request from a session

On the **Changes** tab, a repository with something to deliver has a **Pull request** button. It
opens three steps, one button at a time, and each one is your click:

1. **Commit.** The changes go to a new branch, named after the session (`triage/…`, yours to
   change), cut from the branch the repository is on. That branch is the one the pull request will
   ask to merge into; it is never committed to from here. The message starts as the session's
   title and its findings, and its first line becomes the title of the pull request. Untick a file
   to leave it out. The repository's own commit checks run, and when one refuses, what it said is
   shown and your changes stay where they are. A commit stays on this Mac.
2. **Push.** The new branch, and no other, is pushed to `origin` with your own git login. The app
   holds no password and no token, and never forces a push.
3. **Pull request.** A link opens the server's own page for a new pull request in your browser,
   with the title and the description filled in. Creating it is your click there. This is built
   for GitHub, GitHub Enterprise, GitLab and Bitbucket; for any other server the sheet gives you
   the branch name to open by hand.

A later change in the same session goes onto the same branch with another commit and push. If the
agent committed by itself onto the branch the work started from, the sheet offers to move those
commits to a branch of their own and sets the started branch back to where the server has it. The
app remembers which branches it made in the repository's own git settings
(`branch.<name>.triage-base`), so nothing depends on the page staying open.

## Claude

Choose **Claude** in the agent menu of the prompt box. Nothing else changes: the same tools, the
same approvals and auto-run, the same JSON answer, the same panels.

**How it is reached.** The chat panel of the Claude Code extension cannot be driven by another
program. The one door it has is a link that opens the panel with a prompt typed in and not sent.
So Triage Bridge runs Claude Code itself, once per prompt, in its scripted mode (`claude -p`). It
uses the copy of Claude Code that ships inside the Claude Code extension, so there is nothing more
to install, and that copy uses the login and the settings you already have, the same as the panel.

```
 Triage Bridge ──starts──▶ Claude Code ──asks for a tool (MCP, private socket)──▶ Triage Bridge ──▶ app decides
```

- **Only the app's tools.** Claude Code's own tools (Read, Edit, Bash and the rest) are switched
  off for these runs. The tools the app offers with the prompt are served to Claude Code over MCP
  for the length of the run, through a Unix socket in a folder only you can open, so nothing
  listens on a network port. Every call goes to the app, where the rules below decide. If Claude
  Code asks for permission to run anything else, the bridge answers no.
- **Your settings, not the folder's.** The run happens in the folder open in VS Code, with your
  own Claude Code settings and your organization's. The settings and hooks of the open folder
  itself are not loaded.
- **Models.** **Automatic** is Claude Code's own default. The list offers `opus`, `sonnet` and
  `haiku`. Add others, such as the full model id your cloud provider uses, in the VS Code setting
  `triageBridge.claudeModels`.
- **Going on in VS Code.** An answer ends with **Continue in the Claude panel**, which opens that
  conversation in the Claude Code extension.
- Every prompt uses your Claude plan or API account the way a message in the panel does.

**What it needs.** The Claude Code extension, installed and signed in, and Triage Bridge 0.0.4.
The **Bridge details** panel shows which Claude Code was found, its version and whether it is
signed in. A standalone `claude` command on your Mac works too, and `triageBridge.claudePath`
points at one that is somewhere unusual. The Claude Code extension's own settings
`claudeCode.environmentVariables` and `claudeCode.claudeProcessWrapper` are honoured.

**What an organization can switch off.** Claude Code obeys the settings an administrator manages,
and a few of them keep the app's tools from reaching it: a managed MCP configuration
(`managed-mcp.json`), an MCP allowlist or `allowManagedMcpServersOnly`, and `disableSideloadFlags`.
The tool server the bridge adds is named `triage`. When one of these is in the way the run fails
with `claude_tools_blocked` and says so, instead of answering without the tools. Chat with every
tool switched off (**Options**, then **Choose** next to Tools) still works.

## Looking at a cluster

Log in the way you always do, in Terminal (`oc login …`), or from the page: the **Clusters** menu
of the prompt box lists your clusters, shows which logins still work, and has **Log in again** and
**Add cluster**. Signing in from the page runs `oc login` for you. With an API address it opens
your browser, and the token goes from the cluster to `oc` without passing through the app. Pick
the clusters a session is about, or pick none and name one in the prompt. Then ask, or click the
**Check my project with oc** sample, and send. The model calls `run_oc` by itself. Each command it runs appears in the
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

## Watching a namespace

**Monitoring**, in the sidebar, is where the app keeps an eye on a cluster for you. **Add a
watch** takes a cluster and a namespace, and optionally a label selector (`app=checkout`) and
regular expressions of your own. From then on the app looks at that namespace every 30 seconds,
and what goes wrong shows as a **signal**:

| Signal | Raised when |
| --- | --- |
| Crash loop | a container is in `CrashLoopBackOff` |
| Out of memory | a container was `OOMKilled` |
| Image pull | a pod waits on `ImagePullBackOff` or `ErrImagePull` |
| Container cannot start | a pod waits on `CreateContainerConfigError` and the like |
| Restarts | a container restarted between two looks |
| Probe failing | a readiness or liveness probe fails on a pod that is otherwise up |
| Warning event | any other `Warning` event of the namespace happened lately |
| Log error | a pod logged a line at error level, an exception, a traceback or a panic |
| A pattern of yours | a log line matches one of the watch's own expressions |

One fault is one signal, however often it happens: it is counted up, and it keeps the lines that
show it. A crash loop carries the state of the pod, the events about it and the end of the log
the container wrote before its last restart. An error carries its stack trace. Numbers and ids
are taken out before two error lines are compared, so `order 4711 failed` and `order 4712 failed`
are the same fault. A single error line is a quiet signal that does not count on the sidebar's
badge; it becomes a warning when it comes with a stack trace or comes back five times.

**Triage this** on a signal opens the prompt box with what the watch saw already written in it,
and the cluster picked. Nothing is sent until you send it, so you choose the agent and the
repositories first, or add what you know. The signal is then marked as triaged and leads to its
session. **Dismiss** takes a signal off the list; it stays dismissed while the fault goes on, and
is forgotten a day after the fault stops.

**Show the log** on a watch shows what its pods wrote, as the app read it, with error lines marked.
It can be narrowed to one pod or to errors only.

How it looks, so you can judge what it does to a cluster:

- A look is a handful of commands that end: `oc get pods`, `oc get events` and `oc logs` for up
  to ten pods (the ones in trouble first, the others in turn). They pass the same read-only
  allowlist as an agent's commands, and run with your own login. **Nothing streams and nothing
  stays connected**: there is no `oc logs -f` and no `--watch`.
- Logs are read from where the last look stopped (`--since-time`). The first look at a pod reads
  its last 200 lines, and only what was written in the last 15 minutes can raise a signal, so
  adding a watch does not bring up last week's errors.
- Log lines are kept in memory only, 5,000 per watch. Watches and signals are kept in
  `~/.triage-agent/watches.json`, readable only by you, so they are there after a restart. A
  signal holds the few lines that show it, after the same redaction as any command output.
- A watch whose login has expired says so and tries again less and less often, at most every ten
  minutes, until you have signed in and pressed **Look now**.
- There can be 20 watches. Set `TRIAGE_WATCH_ENABLED=false` before starting the app to keep
  watches without looking at them by themselves. The pace and the sizes are under `triage.watch`
  in `application.yml`.

To try it with no cluster, start the app with the stand-in CLI as above and add a watch on the
namespace `demo`: one pod of three is crash looping there.

The rules that read a log are in `backend/src/main/java/com/triage/agent/watch/domain/LogDetector.java`,
and the ones that turn a look into signals in `Sightings.java` beside it.

## Repositories

The app keeps the repositories it works on in one folder, `~/triage-workspace`, one sub-folder per
repository. It does not matter which folder VS Code has open, or whether that folder is a git
repository.

- **Name a repository in a prompt** and the model calls `use_repo`. If the repository is already
  in the workspace it is used as it is, after a fetch. If it is not, it is cloned. Either way the
  model gets the folder back and works there.
- **Or add one yourself** in the **Repositories** menu of the prompt box: paste a clone URL, or
  type `owner/name`. Picking a repository there, or a branch of it, fetches and fast-forwards it.
- The **Repositories** panel, behind the status line at the bottom of the sidebar, lists what is in the
  workspace, with branch, last commit, uncommitted changes and how far behind the remote it is.
  **Update** fetches and fast-forwards one repository.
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

## Files in the workspace

The model reads and changes files with three tools the app runs itself, so they work the same for
every agent:

- `read_file` returns a file with its line numbers, which is what lets the model name the file and
  the line it means. It never asks.
- `edit_file` replaces an exact piece of a file's text. The piece must be in the file once, or
  the call is refused with a hint (a wrong indentation, a second occurrence), so a change lands
  where it was meant or not at all. Several changes in one call are made together or not at all.
- `write_file` writes a whole file, creating it and its folders when they are not there.

A change waits for your approval, and auto-run gives it. Before you approve you see what will be
taken out and put in; afterwards the step shows the same lines, red and green, with the line
number. These tools work **inside the workspace folder only**: a path that leaves it (absolute,
`..`, or through a link) is refused, and git's own files under `.git` are left alone. A file that
may hold credentials (`.env`, a key, `.npmrc`) always waits for you, to read as well as to change.

Pictures attached to a prompt are kept in the same folder, under `uploads/`. `read_file` reads
text, so asked for a picture it says where the model sees it instead. See [Pictures](#pictures).

## Shell commands and VS Code's own tools

Ask for something that needs the command line, or click the **Look at a repository** sample. The
model can call:

- `triage_run_command`, which Triage Bridge runs itself: one shell command, with your normal
  `PATH`. It starts in the workspace folder (see [Repositories](#repositories)) unless the model
  names another. Each call is a new shell. A command gets no input, 60 seconds by default (10
  minutes at most) and a size limit on its output.
- The tools registered in VS Code that work from outside it: Copilot's tools for reading and
  searching, and tools from other extensions and MCP servers.

**VS Code's own tools for changing files and running things are not offered.** Copilot's editors
(`copilot_replaceString`, `copilot_multiReplaceString`, `copilot_insertEdit`, `copilot_createFile`,
`copilot_applyPatch`), `run_in_terminal`, `run_task` and the like write into VS Code's chat view.
Called from anywhere else they answer "Invalid input", or stop on a dialog in VS Code that the app
can neither show nor answer, which looks like an approval prompt that auto-run ignored. The app's
own `edit_file`, `write_file` and `triage_run_command` do the same work under the app's approval
rules. If a tool of VS Code's that is still offered turns out to need the chat view, the model is
told so in plain words and the tool is not offered again until the app restarts.

**Options**, then **Choose** next to Tools, lists every tool, grouped by who runs it, and says
which run without asking. All of them are on. Switch one off there if the model keeps reaching for something
you do not want; the page remembers what you switched off. One prompt can carry 120 tools, which is
as many as the models accept. When there are more, the app's own tools, the command tool and
VS Code's read-only tools go first.

**Approvals.** Tools that only read (read a file, search, list) run straight away. Every other call
stops and shows **Approve** and **Deny** in the answer. Nothing runs while it waits, and the tab
title shows that an approval is needed. No answer in 30 minutes counts as a denial.

**Auto-run.** The **Auto-run** switch in the prompt box approves those calls for you. It is off until you switch it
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

It reads what the shell would **run**, not what a command is merely given. A risky word in data
stops nothing: `grep -rn "rm|kill" src`, `git commit -m "remove the kill switch"`, a file written
with a here-document whose text says `truncate`, a search for `import\.meta\.env`. What a shell is
handed to run is still read, however it is wrapped: `bash -c "rm -rf build"`, `echo "$(rm x)"`,
`xargs rm`, `find … -exec rm`, a here-document fed to `sh`.

Things to know:
- Output passes the same redactor as `oc` output before the model sees it.
- The VS Code setting `triageBridge.allowTools` switches all of this off in the extension.
- Every approval, denial and auto-approval is written to the app's log.

## Triage with Devin

Pick **Devin** in the agent menu of the prompt box and send, as with any other agent. The same
repositories and the same cluster go with the prompt, the session opens in the same chat window,
and it is listed in the same sidebar. What differs is behind the box: Devin cannot reach your Mac
or your clusters, so the app gathers the cluster evidence with your read-only oc login, sends any
repository Devin cannot clone itself (usually the `-cd` repository) from the workspace copy, shows
you all of it in the chat before anything leaves your Mac, and starts the session with a playbook
written for the repositories, or one of yours. A skill attached with `!` is sent too.

In the chat, the app's own steps fold into *Worked for* lines, Devin's messages are plain text,
and what needs you is a card: **Send to Devin** after the review, **Approve** or **Decline** when
Devin asks this Mac to run something, and the **Diagnosis** with its pull request or patch at the
end. What Devin asks for is a read-only `oc` command or any other command line (a `grep` in a
checkout, a `curl` to a service only your Mac reaches): it runs here with your rights, and what
it prints goes back with credentials masked. Every request asks you first unless you switch that
off for the session; a risky command always asks, and so does production. While Devin has the session, a card above the reply box shows its plan as a
checklist, what it is doing now, a link that opens the session in Devin, and when the app last
checked: Devin pushes nothing, so the app asks every few seconds. The reply box messages Devin. If your connection to Devin refuses file
uploads, the evidence is sent as messages instead. One thing is narrower than for Copilot and
Claude today: Devin gets its evidence from one cluster and one namespace per session. Setup, what
is sent, what never leaves your Mac, and a stand-in Devin for trying it:
[docs/DEVIN.md](docs/DEVIN.md).

## The checks

The page keeps score, once for each agent. The status line at the bottom of the sidebar opens
**Setup and status**, which holds how to connect VS Code while it is not connected, the checks of
the agent in VS Code, the **Devin checks**, the repositories, the clusters and the bridge details. A check is only recorded when it passes with the real
extension, never with the fake bridge.

| Check | How to pass it |
| --- | --- |
| Extension installed and connected | Install the `.vsix` and reload VS Code. The status bar shows **Triage Bridge** |
| Copilot ready, or Claude ready | Run **Triage Bridge: Ping Copilot** and choose **Allow**, or **Triage Bridge: Ping Claude** |
| Prompt round trip | Send the **Say hello** sample and watch the answer stream in |
| Structured answer | Send the **Structured diagnosis** sample, or turn on **JSON answer** under Options. A parsed answer with a confidence bar appears |
| Tool call (optional) | Send a prompt that needs a tool, such as one of the last two samples. The agent calls it and uses what comes back |
| Real oc command (optional) | Send the **Check my project with oc** sample. The agent runs at least one `oc` command that succeeds |
| Repository workspace (optional) | Send the **Look at a repository** sample. The agent lists the workspace, or gets a repository cloned or reused |
| Command on this Mac (optional) | Ask for something that needs a shell command, such as the last commits of a repository, and approve it. It runs and its output comes back |

If a check fails, the **Bridge details** panel and the command **Triage Bridge: Copy Diagnostics**
show what the extension can see: VS Code version, whether the Language Model API exists, whether
Copilot Chat and Claude Code are installed, which Claude Code was found and whether it is signed
in, and which models are offered. The error code on a failed run says which wall was hit:

| Code | Meaning |
| --- | --- |
| `no_permission` | Copilot: consent was not given yet. Run **Triage Bridge: Ping Copilot** and choose **Allow** |
| `no_models` | Copilot offers no models to extensions. Check sign-in, licence and organisation policy |
| `blocked` | Copilot refused the request (quota or content policy) |
| `lm_api_missing` | VS Code is older than 1.95 or the API is disabled |
| `tools_unsupported` | Chat works but tool calling is not available in this VS Code |
| `claude_not_found` | Claude Code is not on this Mac, or not where `triageBridge.claudePath` says. Install the Claude Code extension |
| `claude_not_signed_in` | Open the Claude panel in VS Code and sign in |
| `claude_too_old` | This Claude Code cannot switch its own tools off. Update the Claude Code extension |
| `claude_tools_blocked` | An organization policy keeps the app's tools from Claude Code. See [Claude](#claude) |
| `claude_limit` | Claude's usage or rate limit was reached |
| `claude_refused` | The request was refused, usually by an organization policy or a missing permission |
| `claude_failed`, `claude_error` | Claude Code stopped, or reported a failure. The message carries what it said |
| `model_not_found` | The chosen model is not one this agent can use |
| `agent_unknown`, `agent_unavailable` | The connected Triage Bridge does not have that agent, or it is not ready. Update the extension |
| `bridge_offline` | VS Code is closed or the extension is not connected |
| `too_many_tool_rounds` | The model kept calling tools after being told its limit was used up |

## Layout

```
frontend/        React 19 + Vite + TypeScript + Tailwind v4, one page
backend/         Java 21 + Spring Boot WebFlux, hexagonal slices under com.triage.agent:
                 bridge (agents, sessions, runs), cluster (oc), workspace (git), skill,
                 watch (log monitoring)
triage-bridge/   the VS Code extension (TypeScript, bundled with esbuild)
scripts/         build.sh, run.sh, e2e.mjs, fake-oc.sh
prebuilt/        the built jar and .vsix, committed for machines that cannot reach Maven or npm
```

### Agents

Copilot and Claude are two implementations of one small interface. Everything around them is
shared, so nothing about tools, approvals, auto-run, streaming or the JSON answer is written twice.

| Where | The seam | What is shared |
| --- | --- | --- |
| Extension | `AgentGateway` in `triage-bridge/src/agent.ts`: `describe()`, `run()`, `describeError()`. Implemented by `copilotGateway.ts` and `claude/claudeGateway.ts`, listed in `extension.ts` | `BridgeClient`: the connection, the pairing, tool calls, cancelling, the tool round budget, error reports |
| App | `AgentPort` in the bridge slice. `VsCodeBridgeAdapter` implements it for every agent the extension reports | `BridgeUseCase`: toolsets, the approval gate, auto-run, the workspace folder, the replayable event stream, the JSON answer |
| Page | The agent list in `/v1/bridge/status`, and one entry per agent in `frontend/src/lib/agents.tsx` for the words only that agent needs | Every component: they take the chosen agent as a value |

A gateway offers the app's tools to its agent in whatever way that agent takes tools (Copilot:
VS Code's tool-calling API; Claude Code: an MCP server), sends every call through `onToolCall`,
and never runs one itself. A new agent in VS Code is one new gateway, one line in `extension.ts`
and one entry in `agents.tsx`. The app needs no change, because the extension reports its agents.

Devin is not one of these. It is not reached through VS Code and does not take the app's tools, so
on the backend it has a slice of its own (`com.triage.agent.devin`). On the page it is not
separate: `App.tsx` adds it to the agent menu, `lib/devinRequest.ts` turns what the prompt box
holds into a Devin request, and `components/devin/DevinSession.tsx` draws its session in the same
`chat/Thread` window every session uses. An agent never gets a tab, a page or a form of its own:
what only one agent needs goes under **Options** in the box, and what only its sessions show is a
card in the chat.

### What a slice adds to a prompt

The bridge slice runs the session and knows nothing about git, `oc` or skill files. The other
slices plug into it through two of its ports:

| Port | What a slice gives | Who implements it |
| --- | --- | --- |
| `ToolbeltPort` | Tools the model may call, and what the model is told about them | `cluster` (`run_oc`), `workspace` (`use_repo`, `list_repos`; `read_file`, `edit_file`, `write_file`), the bridge slice itself (the plan, the question and the report, the sample tool) |
| `SelectionPort` | The words that tell the model what the person picked in the prompt box, and a refusal in plain words when a pick no longer exists | `workspace` (repositories: folder, branch, last commit, how far behind), `cluster` (clusters: the `--context` to pass, the projects used there), `skill` (the text of each attached skill) |

Something new to pick in the prompt box is one more `SelectionPort` and one more menu on the page.

### App endpoints

| Endpoint | Purpose |
| --- | --- |
| `GET /v1/bridge/status` | Whether VS Code is connected, its versions, and `agents`: each agent with whether it is available, what it needs if not, its models and its details |
| `POST /v1/agents/refresh` | Ask the agents for their state again, for example after signing in |
| `GET /v1/toolsets` | The sets of tools the app can offer to the model. `all` holds every tool and is what the page sends; `session` (the question and the report), `oc`, `repos`, `sample` and `vscode` (while a window offers tools) are its parts |
| `GET /v1/clusters` | Your `oc` logins, as `contexts` and grouped by cluster as `clusters`. Add `?check=true` to test each login |
| `POST /v1/clusters/login` | Sign in to a cluster with `oc login`. Body: `server` (an API URL, signed in through the browser), or `command` (a pasted `oc login --token=… --server=…` line, run once and not kept). A password is refused |
| `GET /v1/workspace` | The workspace folder and the repositories in it |
| `POST /v1/workspace/repos` | Clone a repository into the workspace, or reuse it. Body: `repo`, optional `branch`, `update` (fetch and fast-forward) |
| `GET /v1/workspace/repos/{name}/branches` | The branches of a repository in the workspace, newest first. Add `?refresh=true` to fetch first |
| `GET /v1/workspace/uploads/{file}` | A picture that was attached to a prompt, as it was saved in the workspace's `uploads` folder |
| `GET /v1/workspace/changes` | What is different in repositories of the workspace right now, compared with their last commit: the changed files, how many lines each gained and lost, and the lines themselves. `?repo=` names a repository's folder and can be repeated; `diffs=false` leaves the lines out. Each repository also says `ownBranch` (it is on a branch the app made for a pull request) and `unpushed` (how many commits a push would send). Only reads: nothing is staged, and git takes no lock |
| `GET /v1/workspace/repos/{name}/pull-request` | Where a repository of the workspace stands on the way to a pull request: its `branch`, the `base` the request would go into, `ownBranch`, `changedFiles`, `unpushed` and `commits`, `pushed`, who git says you are (`identity`), the server (`remote`: `host`, `kind` of `github`, `gitlab`, `bitbucket` or `unknown`, `web`) and, once the branch is pushed, the `url` where the request is created in a browser, filled in with `title` and `description`. A name that is no repository there, or a repository with no branch checked out or no origin, is answered with a sentence in `problem`. Only reads |
| `POST /v1/workspace/repos/{name}/commit` | Commit changed files onto a branch of their own. Body: `branch` (a new name, or the name of the branch the app made earlier), `message`, `files` (paths in the repository). A new branch is made from the one that is checked out and the commit holds the listed files only; hooks run, nothing is amended, and the branch the work started from is never committed to. With `files` empty, commits an agent already made there move to the new branch. Answers `plan`, `done`, and when it was refused a sentence in `problem` with git's own lines in `output`. Nothing leaves the machine |
| `POST /v1/workspace/repos/{name}/push` | Push the branch the app made, with your own git login: `git push -u origin <branch>`, never forced, never any other branch. Answers `plan` (now with `url`), `done`, `problem` and `output`. The app holds no token and calls no hosting service: the pull request itself is created by you, at `url` |
| `GET /v1/skills` | The skills that can be attached to a message (`id`, `name`, `description`, `source`, `body`), and `folder`, where your own are kept |
| `POST /v1/prompts` | Say something to an agent. Body: `prompt`, optional `conversation` (the session to carry on; a new one when left out), `agent` (`copilot` or `claude`; the first one listed when left out), `modelId`, `structured`, `toolset`, `autoRun`, `tools` (names to offer, for `all` and `vscode`), `repos` (folder names in the workspace) and `clusters` (context names), which stay with the session until a later message sends them again, `skills` (ids, for this message only) and `images` (pictures for this message only, each with `name` and `dataUrl`). Answers with `id`, `conversation` and `images` (each picture's `name`, its `path` in the workspace, `mimeType` and `bytes`). 400 when a pick does not exist or a picture is not one, 404 when that session is no longer kept, 409 while it is still answering |
| `GET /v1/sessions` | The sessions with Copilot and Claude that the app keeps, newest first: `id`, `title`, `created`, `updated`, `messages`, `state` (`working`, `waiting`, `answered`, `findings`, `failed`, `stopped`, `interrupted`), `agent`, `repos`, `clusters`. Also `folder`, where they are kept |
| `GET /v1/sessions/{id}` | One session as the page opens it: `summary`, `turns` (each prompt with its `events` and when each happened, `times`), and `activeTurn` when a prompt is being answered now, whose events are followed on `/ws/prompts/{id}` |
| `DELETE /v1/sessions/{id}` | Remove a session for good. 409 while it is answering |
| `GET /v1/projects` | Saved projects, sorted by name: `projects` (each with `id`, `name`, `repos` (`name`, `origin`, `branch`), `clusters` (`server`, `context`, `name`), `skills`, `agent`, `createdAt`, `updatedAt`) and `place`, where they are kept (`~/.triage-agent/projects`, one file each, folder `700`, files `600`) |
| `POST /v1/projects` | Save a project. Body: `name` (1 to 80 characters), `repos`, `clusters`, `skills` (at most 5), optional `agent`; at least one repository or cluster. Credentials in an `origin` are taken out before it is saved. 201 with the project, 400 with what to change, 409 when another project has that name |
| `PUT /v1/projects/{id}` | Replace a project with the same body; it keeps its `id` and `createdAt`. 404 when it is gone |
| `DELETE /v1/projects/{id}` | Remove a project. 404 when it is gone |
| `POST /v1/prompts/{id}/cancel` | Stop a run |
| `POST /v1/prompts/{id}/approvals/{callId}` | Answer an approval request. Body: `approve` |
| `POST /v1/prompts/{id}/answers/{callId}` | Answer a question the model asked. Body: `answer` |
| `WS /ws/prompts/{id}` | The run's events: `chunk`, `tool_call`, `approval_requested`, `approval_resolved`, `tool_result`, `plan` (the model's plan as it stands now), `question`, `answered`, `findings`, `nudged` (the model was told to carry on), `parsed`, `parse_error`, `done` (with `session` when the agent keeps the conversation), `error` |
| `WS /ws/bridge` | Where the extension connects. Protocol in `triage-bridge/src/protocol.ts` |
| `GET /v1/watches` | Log monitoring: `watches` (each with `state`: `starting`, `ok`, `paused`, `login_expired`, `failing`, and `pods`, `unhealthy`, `open`), `signals` (open ones first, the loudest and latest at the top), `attention` (open signals that are at least a warning), `enabled` and `pollSeconds` |
| `POST /v1/watches` | Start a watch. Body: `context` (the cluster login), `namespace`, optional `cluster` (its name on the page), `selector`, `patterns`. Answers when it has looked once. 400 with the reason when it cannot be watched |
| `DELETE /v1/watches/{id}` | Stop a watch and forget its signals |
| `POST /v1/watches/{id}/pause` | Body: `paused`. Taking a watch up again looks at once |
| `POST /v1/watches/{id}/check` | Look now. Answers when the look has ended |
| `GET /v1/watches/{id}/logs` | What its pods logged, as the app read it. `after` (only lines numbered higher, which is the `last` of the answer before) and `pod` |
| `GET /v1/signals/{id}` | One signal with its watch and `prompt`, the message a session about it starts from |
| `POST /v1/signals/{id}/state` | Body: `state` (`open`, `triaged`, `dismissed`) and, with `triaged`, `session` |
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
- A watch reads a namespace with the same read-only commands and your own login, on a timer, and
  keeps nothing open to the cluster. What it keeps on disk is the watches and their signals, each
  with the few redacted lines that show it, in a file only you can read. A page cannot choose the
  commands: it names a login and a namespace, and both are checked before anything runs. See
  [Watching a namespace](#watching-a-namespace).
- Saved sessions hold what the agent read: command output, file contents, log lines. They stay on
  this Mac, in files only you can read (`~/.triage-agent/sessions`, folder `700`, files `600`),
  and are never sent anywhere except back to the agent when you carry a session on. The app adds
  no cluster token and no password to them, because it never has one. What a command printed is
  kept as you were shown it, so remove a session if a command printed something it should not have.
- Shell commands and VS Code's tools run only after your approval or under auto-run. See
  [Shell commands and VS Code's own tools](#shell-commands-and-vs-codes-own-tools).
- The file tools reach the workspace folder and nothing else, whatever path a model asks for, and
  a change waits for your approval or auto-run. See [Files in the workspace](#files-in-the-workspace).
- A picture attached to a prompt is taken for what its first bytes say it is, not for what it is
  called: anything but a PNG, JPEG, GIF or WebP is refused, an SVG included. Its name is rewritten
  to small letters, digits and dashes, so it cannot lead out of `uploads/`, and it never replaces
  a file that is there. The page is served pictures from that folder only. Pictures go where the
  session goes: to the agent you chose, and nowhere else. See [Pictures](#pictures).
- Claude Code runs with its own tools off and gets the app's tools through a Unix socket in a
  folder only you can open, which exists for the length of one run. No network port is opened, and
  the app holds no Claude credentials: Claude Code uses its own login. See [Claude](#claude).
- Repositories are cloned with your own git login, into the workspace folder only, and never over
  something that is already there. A clone from a server the workspace has not used before waits
  for you. See [Repositories](#repositories).
- The cluster list sent to the page and to the model holds context names, never tokens.
- Signing in to a cluster is `oc login` run by the app: through your browser, or with a login
  command you paste. The app does not keep or log the token (the log shows `--token=[hidden]`),
  and a command that carries a password is refused before anything runs.
- What a session holds (your messages, the model's replies, tool output after redaction) stays in
  the app's memory on this Mac and goes nowhere but to the agent you chose.
- A skill is text the model is asked to follow. It gives the model no tool it did not have and
  lifts no rule: `oc` stays read-only, and commands still wait for approval. Skills in a
  repository are written by whoever can push to it, so read one from a repository you do not know
  before you attach it. The skills menu says where each one comes from.
- What the model is told about a picked cluster is its context name and the projects you have
  used there, never a token. A context that `oc` named itself has the cluster's host in its name.

## Development

```bash
./scripts/build.sh           # tests and builds everything, refreshes prebuilt/
node scripts/e2e.mjs         # starts the jar and drives both agents with the fake bridge, a fake oc and a local git repository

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

The fake bridge brings both agents. Its Copilot is a script. Its Claude is the real Claude gateway
running `dist/fake-claude.js`, a stand-in for the `claude` command that prints what Claude Code
prints and calls the app's tools over MCP as Claude Code does. `FAKE_CLAUDE_MODE=signed-out`,
`mcp-blocked`, `mcp-failed` or `old` makes it misbehave the way a real install can. To put a real
Claude Code behind the fake bridge instead, set `TRIAGE_FAKE_CLAUDE_PATH` to the `claude` command.

Settings (`--name=value` after `run.sh`, or an environment variable such as
`TRIAGE_WORKSPACE_DIR`): `triage.oc.path` (which `oc` to run; found on the `PATH` when empty),
`triage.oc.timeout-seconds` (30), `triage.oc.max-output-chars` (20000), `triage.workspace.dir`
(`~/triage-workspace`), `triage.workspace.git-base` (where `owner/name` is cloned from),
`triage.workspace.trusted-hosts` (`github.com`), `triage.workspace.git-path`,
`triage.workspace.clone-timeout-seconds` (900), `triage.workspace.fetch-timeout-seconds` (120),
`triage.skills.dir` (`~/.triage-agent/skills`), `triage.sessions.save` (`true`; `false` keeps
sessions in memory only).

Port 8790 was chosen so the app can run next to Atlas. Use `./scripts/run.sh --server.port=8791`
to change it, and set `triageBridge.serverUrl` in VS Code to match.
