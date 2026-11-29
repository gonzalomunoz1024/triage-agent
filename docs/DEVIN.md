# Triage with Devin

Pick **Devin** in the agent menu of the prompt box, pick the repositories and the cluster as for any
other agent, and send. Devin is driven only through its API and works in its own
machines: it cannot reach your Mac, cannot reach your clusters, and can only clone the
GitHub repositories synced to its organization (and pull from Artifactory). So the app does the parts
that need your machine and your logins, and Devin does the diagnosis and the fix. When Devin needs
something only your Mac can get, it says which command it wants run, and the app runs it here once
you approve and sends back what it printed.

```
 You ─▶ Triage Agent (your Mac)                                  Devin (its own machines)
        1. oc, read-only, with your login ─▶ logs per container,
           events, describe, config maps ─┐
        2. git clone of any repo Devin    │
           cannot see, zipped            ─┼─▶ 3. upload (or send as  ─▶ 5. session: reads the
        4. your playbook, or one          │      messages)               evidence, clones the synced
           generated from the repos      ─┘                              repos, finds the cause,
        6. follows the session, relays your answers  ◀──────────────     opens a pull request
        7. runs the commands Devin asks for (read-    ◀── "I need more: oc logs ...,
           only oc, grep, curl ...), once you              curl https://..."
           approve, and answers                      ──▶
```

There is no Devin page. A session with Devin starts from the same prompt box, is listed in the same
sidebar and opens in the same chat window as a session with Copilot or Claude. What only Devin needs
is under **Options** in the box while Devin is the chosen agent:

| Option | What it does |
| --- | --- |
| Environment | Listed when a picked repository is a deploy repository (its name ends in `-cd`). Picking one fills in the namespace and picks its cluster |
| Namespace | Where evidence is collected, on the first cluster picked in the box. Empty sends no cluster evidence |
| What to look at, Logs from the last | Narrow the evidence to some workloads, and say how far back logs go |
| How each repository reaches Devin | Ticked: Devin clones it itself. Unticked (the default for a `-cd` repository): the workspace copy is sent from this Mac, on the branch picked in the box |
| Playbook | One written for these repositories, one of yours, or none. A skill attached with `!` is sent whichever is chosen |
| Show me the evidence before it is sent | On by default. Nothing leaves this Mac until you press **Send to Devin** in the chat |
| Run Devin's read-only requests without asking | Read-only `oc` commands only, only inside the namespace above, and never for production. The switch for other commands is in the chat, see step 7 below |
| Spending cap | In ACUs, for this session |

Devin's mode (normal, fast, lite, ultra) is in the agent menu, where another agent's model is.
Pictures are dropped anywhere on the page, pasted, or picked with the picture button, at the start
and with any later message. The **Devin checks** are in **Setup and status**,
behind the status line at the bottom of the sidebar.

## Devin and Copilot side by side

| | Copilot | Devin |
| --- | --- | --- |
| Where it runs | In VS Code on your Mac | In Devin's own machines, through its API |
| Where a session starts and shows | The prompt box, the sidebar, the chat window | The same three |
| Is everything set up? | Checks card | Devin checks card (settings, sign-in, uploads, playbooks, oc, git) |
| Looking at the cluster | Calls the read-only `oc` tool itself | The app collects first, then runs the read-only `oc` commands Devin asks for |
| Running a command on your Mac | Calls the shell tool itself | Asks for it in a message; the app runs it and sends back what it printed |
| Before a command runs | Approve or Deny, or Auto-run | Approve or Decline, or two switches: one for read-only `oc` inside the triage's namespace, one for other commands |
| Repositories | The repository workspace | The same workspace; a repository Devin cannot see is fetched and sent |
| Which model | Copilot model picker | Devin mode picker |
| Changing things | Shell commands on your Mac, with approval | In its own machines: Devin opens a pull request, or hands back a patch. It is told to ask your Mac only for commands that look |
| Waiting on you | Tab title, a mark in the sidebar and the approval card | Tab title, a mark in the sidebar, a count next to Devin in the agent menu, and the request card |
| Trying it with no account | Fake bridge, labelled Test mode | Stand-in Devin, labelled Test mode |

Two differences are on purpose. Devin has no tool that reaches your Mac: it asks for a command in a
message, and the app decides under the rules in step 7 below whether the command runs, waits for
you, or is refused. And Devin's API has no streaming, so its messages arrive every few seconds
instead of word by word.

## What happens in a triage

1. **Evidence.** For the namespace you name, the app runs the same read-only `oc` tool Copilot uses,
   with your own login. Every command passes the read-only allowlist and every output is redacted
   before it is written. What is collected:
   - every pod with its containers, readiness, restarts and why it last stopped;
   - for each thing you name under *What to look at* (several are fine: a deployment, `kind/name`
     for a stateful set, daemon set or deployment config, a pod, or a label selector): its
     definition, `describe`, rollout history, and its pods;
   - for each pod looked at: `describe`, and **one log per container**, so a chatty sidecar cannot
     push the application's lines out, plus the previous run of each container that restarted, and
     init containers when the pod is not ready;
   - with nothing named, the deployments are read from the deploy repositories: each picked code
     repository `X` stands for its deploy repository `X-cd`, which is cloned next to it into the
     workspace when missing and pulled when present. The release whose `namespace` (and
     `clusterURL`, when the login says which cluster) matches is picked, or the environment chosen
     under Options, and the chart is rendered with `helm template` when helm is installed, else its
     templates are read. A deploy repository found this way is also sent to Devin;
   - **logs only ever come from the pods of those workloads.** A namespace is often shared, so the
     logs of other pods are never collected: other unhealthy pods are named in the observations,
     without their logs. When no deployment can be found, no pod logs are collected at all, and the
     timeline says why. A follow-up `oc logs` of another pod always waits for your approval, even
     with auto-collect on;
   - the config maps the workloads read (credentials masked), warning events and all recent events,
     what else runs in the namespace, services, endpoints, routes, autoscalers, network policies,
     quotas, and CPU and memory per container where the cluster reports them.

   The files are zipped as `triage-evidence.zip` with a `MANIFEST.md` that says what each file is,
   which command made it, and **what the app noticed** (for example "redis-0: not ready, 7 restarts;
   last exit: OOMKilled"). Devin is told these are observations to check, not conclusions.
2. **Environment.** When a picked repository is a deploy repository, Options lists its
   environments from `k8s-cd/releases/<group>/<env>/<infra>/values.yaml`. Picking one fills in the
   namespace and the cluster login, and tells Devin which values file belongs to the environment.
   An environment whose cluster has no oc login on this Mac says so, with what to do.
3. **Repositories Devin cannot see.** Untick the repository under *How each repository reaches
   Devin* (it is unticked already for a `-cd` repository) and the app sends the workspace copy, on
   the branch picked in the box. It zips the files without `.git`, build output, dependencies, keystores
   and private keys, masks credentials, and adds a `PACKAGING.md` listing what was left out. A large
   repository is split into parts that each fit one upload.
4. **Review.** By default the app stops here: nothing has left your Mac. The chat shows a card
   with every file; open any of them to see exactly what Devin will get, then press **Send to
   Devin**. A namespace, cluster login or environment that looks like production **always** stops
   for review, whatever Options says.
5. **Playbook.** Use your own playbook, or let the app write one for these repositories. A generated
   playbook is saved in Devin once and reused. If playbooks cannot be saved through your connection,
   the text goes into the prompt instead.
6. **Session.** The app creates a session with the prompt, the synced repositories, the attachments,
   the playbook, tags, the Devin mode and spending cap you chose, and a structured-output schema
   (summary, root cause, category, confidence, evidence, fix, pull request, patch, how it was checked).
7. **What Devin asks this Mac to run.** Devin is told how to ask: a message with a fenced block
   labelled `triage-request` holding one command per line, at most ten. The app runs them here and
   sends back what they printed. Each line is one of two kinds:
   - **A read-only `oc` command**: a line that starts with `oc` or `kubectl` and has no pipes or
     other shell syntax. It is checked word by word against the read-only policy and run without a
     shell, with the triage's namespace and cluster added. One that is not allowed (reading a
     secret, `exec`, any change) is never run, and Devin is told why.
   - **A shell command**: every other line, for what else only your Mac can do. It runs in your own
     shell, in the repository workspace folder, with your rights: `grep` or `git log` in a checkout,
     or an HTTP call with `curl` to a service Devin cannot reach. It gets nothing to read from and
     is stopped after 60 seconds (`triage.devin.commands.timeout`) or when it prints too much. What
     it printed goes back with its exit code, credentials masked.

   The chat shows the request as a card where Devin asked. Each command says which kind it is and
   why it asks. **Approve** runs the allowed ones and sends the output back; **Decline** tells Devin
   to carry on. Two switches under *What Devin may run on this Mac*, at the end of the chat, let
   requests run without asking, for this session only:
   - *Run read-only oc commands without asking me* covers `oc` commands that stay inside the
     triage's own namespace and cluster, and logs only of the triage's workloads;
   - *Run other commands without asking me* covers ordinary shell commands. It is off until you
     turn it on.

   Some commands **always ask**, whatever is switched on: an `oc` command for another namespace or
   cluster, `oc` or `kubectl` inside a pipe (the read-only policy is not applied there), and any
   shell command that deletes, discards local changes, pushes, changes a cluster, stops processes,
   runs with administrator rights, sends data out (`curl` with a body, or with a method other than
   GET) or reads credentials. A request runs by itself only when a switch covers every command in
   it; otherwise the whole request waits for you. Production always asks, and its switches cannot
   be turned on.

   You can also run something for Devin yourself in the same place, one command per line. A line
   that starts with `oc`, or with an `oc` word such as `get` or `logs`, is a read-only `oc`
   command; any other line runs in the shell. What you type there is approved by typing it.

   **What to know before you approve.** A shell command runs as you: it can read what you can read
   and reach what you can reach. The list of commands that always ask is a seat belt, not a
   sandbox: it recognises the common ways a command destroys or sends something, and a command it
   does not recognise is treated as ordinary. So read a request before you approve it, and leave
   *Run other commands without asking me* off unless you would let Devin work in that folder
   unattended. The app does not pass its own settings to these commands (its sign-in for Devin is
   among them), a command that names the app's own settings file always asks, and what they print
   is masked like all other evidence before it is saved or sent.
   To take the shell away altogether, set `triage.devin.commands.shell=off`: Devin is then offered
   only read-only `oc` commands, and any other line is refused with the reason.
8. **Following it.** Devin's API has no feed of what a session is doing and pushes nothing, so the
   app asks: it reads the session and its new messages every few seconds (5 seconds after something
   changed, growing to 30 while nothing does; `triage.devin.poll.first` and `.max`). While Devin
   has the session the chat shows:
   - **a link to the session in Devin**, next to what it is doing, in the bar at the top, and in
     the line under the chat. Every command and file Devin touches is there;
   - **Devin's plan as a checklist** that ticks off, and one sentence on what it is doing now. The
     prompt asks Devin to keep both in the `progress` part of its structured output while it works,
     which is the only place the API lets the app read them. Each step Devin starts is also noted
     in the conversation with its time;
   - **that the app is following**: how long Devin has had the session, what it has spent, when the
     app last checked, how long nothing new has come, and when it checks next. **Check now** asks
     at once. A check that does not get through says why and is tried again.

   The chat also shows Devin's messages as they arrive, a note when it is waiting for
   you, the diagnosis with its confidence, and the pull request. What you type in the box under the
   chat is sent to Devin, and so are pictures you drop, paste or pick there: they are uploaded and
   go with the message. When Devin could not push a change (a repository it cannot
   see), the diagnosis carries a **patch** to download and apply with `git apply`. The tab title and a
   count next to Devin in the agent menu say when Devin needs you, whichever agent is on screen.

Triages are saved under `~/.triage-agent/devin/triages/` (only you can read them). Close the app
while Devin works and the app picks the session up again when it starts. If sending fails, the
evidence stays on your Mac and **Send again** retries without collecting again.

## Setting it up

Put the settings in `~/.triage-agent/devin.properties` (then `chmod 600` it) and restart the app.
Placeholders below; use your company's values. The app reads `APP_TOKEN_DEVIN` too, like Atlas.

```properties
# The API root, without /v3. Calls go to {base-url}/v3/organizations/{org-id}/...
triage.devin.base-url=https://<devin-api-or-your-gateway>/<path>
triage.devin.org-id=<org-id>

# Preferred: OAuth2 client credentials (cached, renewed a minute before expiry, renewed on a 401)
triage.devin.oauth.token-url=https://<identity-provider>/oauth2/token
triage.devin.oauth.client-id=<client-id>
triage.devin.oauth.client-secret=<client-secret>
#triage.devin.oauth.scope=<scope>

# Or a static bearer token instead of OAuth
#triage.devin.token=<token>

# If Java does not trust your gateway's certificate: your company's certificate authority (.pem).
# NODE_EXTRA_CA_CERTS and SSL_CERT_FILE are read when this is not set.
#triage.devin.ca-file=/path/to/company-ca.pem

# Where owner/name is cloned from when Devin cannot see a repository. Not needed when it is the
# same place the repository workspace clones from, or when the repository is already in the workspace.
#triage.devin.git.base-url=https://<your-github-host>

# Optional
#triage.devin.mode=normal
#triage.devin.max-acu-limit=20
#triage.devin.attachments=off                      # never upload; always send evidence as messages
#triage.devin.evidence.max-upload-megabytes=8      # gateways often stop a request at 10 MB
#triage.devin.evidence.redact-patterns[0]=ACC-[0-9]{8}
#triage.devin.review.always-for=(?i)prod|live      # what counts as production here; "off" disables
#triage.devin.commands.shell=off                   # Devin may ask only for read-only oc commands
#triage.devin.commands.timeout=60s                 # how long one shell command may run; at most 10m
```

Then pick Devin in the agent menu and press **Run checks**:

| Check | What it tells you |
| --- | --- |
| Devin settings | Where calls go and how the app signs in |
| Reach Devin and sign in | An authenticated call worked. A certificate Java does not trust is named as such, with the setting to fix it |
| Upload files to Devin | Only known after **Send a small test file** (a few bytes of text). If your connection refuses uploads, the flow still works: see below |
| Devin playbooks | Whether playbooks can be listed and saved; if not, a generated playbook goes into the prompt |
| oc login | How many of your cluster logins work |
| git | git is there for repositories Devin cannot see, and where `owner/name` is cloned from |

### When the connection routes only sessions and messages

A company gateway in front of Devin may route only the session and message endpoints. The app
finds out on the first upload and adapts, and the checks card says so:

- **No uploads:** the evidence is sent as messages right after the session starts: the manifest,
  warning events, the logs of crashed runs and pod descriptions first, as much as fits
  (`inline-max-chars`, 300,000 by default), in messages of at most 25,000 characters each (see
  "How long one message may be" below). The end of a long log is kept, because the crash is
  there. Repository files follow as text. A message that cannot be sent (Devin or the way to it
  is down, even after a few tries) is kept on this Mac, and the session shows how many are
  missing with a button, **Send them now**, that sends them into the running session in their
  order. What arrived is not sent again, and what is kept survives a restart of the app. Screenshots cannot be sent this way, neither at the
  start nor with a later message: a message with pictures is refused in words, and goes when you
  send it without them.
- **How an upload is sent:** as one request that says its length up front (`Content-Length`). A
  gateway has to know how long a body is before it lets it through, and many refuse a body sent in
  chunks of unknown total length with 413 or 411, whatever its size. That is how an HTTP client
  sends a file form unless it is told otherwise, so the app builds the form itself.
- **One file refused for a reason of its own** (its type, for example): only that file is
  affected. An archive goes as text instead, a screenshot is left out and Devin is told, and the
  other files are still tried. Only a connection with no uploads at all (the upload answers 403,
  404, 405 or 501) switches the whole session to text. The chat gives the connection's own answer
  for each file.
- **Uploads only up to a small size** (the upload answers 413, or the connection is closed while
  the file goes out, which is how some gateways say the same): a zip or a repository archive
  that is too large goes as text, as above. A screenshot cannot go as text, so the app tries
  smaller copies of it, as JPEG: each one at about 60% of the size that was just refused, down
  to 64 KB, and it sends the first one the connection takes. So the copy that goes is more than
  half of what the connection allows, and small text stays readable as far as it can. The app
  remembers until it is quit what the connection refused and what it took, so the next picture
  is tried once as it is (the limit may have been raised) and then goes straight at a size known
  to pass. The chat says what happened, with both sizes, and marks the file *sent as a smaller
  copy*; Devin is told it has a smaller copy and to ask if a detail cannot be read. The original
  stays on your Mac as it was. When no size gets through, the chat says at which size the
  connection still refused, and Devin is told it does not have the picture. The app's log has
  the exact sizes tried, which is how to find the connection's limit. A later message with a
  picture works the same way.
- **No playbooks:** the playbook text goes into the prompt.
- **Listing sessions not routed:** the connection check uses another authenticated call.
- **Session options refused** (tags, spending cap, mode): the session is started again without them.


### How long one message may be

Devin refuses a message of 30,000 characters or more: it answers 400 with "Message is too long.
Must be less than 30000 characters." Its API reference names no limit, so the app holds to one of
its own and listens to what Devin answers:

- Nothing the app says to Devin is longer than `triage.devin.evidence.inline-chunk-chars`
  (25,000 by default): evidence sent as messages is packed to that size, and the output of
  follow-up commands and a long message of your own go in parts when they are longer. Each part
  says which one it is ("Part 2 of 3") and all but the last ask Devin to wait for the rest. A
  fenced block that a cut falls in is closed in the one part and opened again in the next. Pictures
  go with the last part. The chat shows your message once, as you wrote it.
- When Devin refuses a message for its length all the same (a lower limit on your side, or a
  setting above Devin's), the app takes over the limit Devin names, cuts the message to a little
  under it and sends that. The same message is never sent again as it was, and what was learned
  holds for every later message until the app is restarted. The session says so in one line:
  "Devin takes shorter messages than the app sent".
- The prompt that starts a session is treated the same way if Devin ever refuses it for its
  length: the session starts with the first part and the rest follows as messages.

## What never leaves your Mac

- Anything, until you press **Send to Devin**, when review is on (the default, and always for production).
- Secrets: the `oc` policy refuses to read them, and Devin's requests for them are refused. A
  request that goes around the policy with a shell (`oc` or `kubectl` inside a pipe) always waits
  for you and says why; do not approve one that reads a secret.
- The app's own settings: a command Devin asked for does not get the variables the app reads its
  settings and its sign-in for Devin from.
- Credentials found in output and repository files: tokens, passwords, keys and connection strings
  are replaced with `[redacted]`. Private keys, keystores and `.env` files are left out of a
  repository archive altogether.
- Whatever your own `redact-patterns` match (customer or account numbers, for example).

Redaction recognises credentials, not business data. Logs can hold customer data no pattern knows
about, which is why the review step exists. The same holds for what a command prints that Devin
asked for after the start: it is masked the same way and kept with the session, where you can open
it, but it goes to Devin as soon as the command has run. Check your firm's rules for what may be
sent to Devin.

## Endpoints

| Endpoint | Purpose |
| --- | --- |
| `GET /v1/devin/status?check=true` | Settings complete, and whether Devin accepted a call |
| `POST /v1/devin/checks?uploads=false` | The set-up checks; `uploads=true` also sends a small test file |
| `GET /v1/devin/environments?repo=` | Environments of a deploy repository in the workspace |
| `GET /v1/devin/playbooks` | The organization's playbooks |
| `POST /v1/devin/playbooks/preview` | The playbook the app would generate for `repos` |
| `POST /v1/devin/triages` | Start a triage (returns at once; work continues in the background) |
| `GET /v1/devin/triages`, `GET /v1/devin/triages/{id}` | Triages |
| `GET /v1/devin/triages/{id}/events` | Server-sent events: the triage on every change |
| `POST /v1/devin/triages/{id}/launch` | Send a triage that stopped for review, or send again after a failed send |
| `POST /v1/devin/triages/{id}/evidence/send-missing` | Sends the evidence messages that did not reach Devin (`unsent` in the triage) into the running session |
| `POST /v1/devin/triages/{id}/messages` | Message Devin (`{"message": "...", "images": [{"name": "...", "dataUrl": "data:image/png;base64,..."}]}`). Pictures are uploaded and go with the message as attachments; the text may be left empty then. 409 when this Devin takes no uploads |
| `POST /v1/devin/triages/{id}/requests/{requestId}/approve` | Run what Devin asked for and send the output |
| `POST /v1/devin/triages/{id}/requests/{requestId}/decline` | Tell Devin the request was declined |
| `POST /v1/devin/triages/{id}/collect` | Run your own commands and send the output (`{"commands": ["oc get hpa", "git -C checkout log --oneline -5"]}`) |
| `POST /v1/devin/triages/{id}/auto-collect` | Turn running read-only `oc` requests without asking on or off (`{"enabled": true}`) |
| `POST /v1/devin/triages/{id}/auto-run` | The same for the other commands Devin asks for (`{"enabled": true}`). 409 for production, and when shell commands are switched off |
| `GET /v1/devin/triages/{id}/patch` | The patch from Devin's answer, as a file |
| `POST /v1/devin/triages/{id}/cancel` | Stop gathering, or end the Devin session |
| `POST /v1/devin/triages/{id}/refresh` | Check the session again |
| `GET /v1/devin/triages/{id}/evidence/{name}` | One gathered file, exactly as sent |

## Trying it without Devin

`scripts/fake-devin.mjs` stands in for Devin's v3 API and an OAuth endpoint (it follows the public v3
docs; it is not Devin). With `scripts/fake-oc.sh` standing in for oc:

```bash
node scripts/fake-devin.mjs &
./scripts/run.sh --triage.oc.path="$PWD/scripts/fake-oc.sh" \
  --triage.devin.base-url=http://127.0.0.1:8791 --triage.devin.org-id=org-demo \
  --triage.devin.oauth.token-url=http://127.0.0.1:8791/oauth2/token \
  --triage.devin.oauth.client-id=demo --triage.devin.oauth.client-secret=demo
```

Pick Devin in the agent menu, then under Options use namespace `demo` and `checkout` under *What to look at*. The stand-in reads the evidence, asks
the app to run six commands, asks you one question, and finishes with a diagnosis and a pull request
link after your answer. Three of the commands are for the cluster (one reads a secret and is
refused). Three are for the shell: a search in the first picked repository that is in the workspace
(`ls` when there is none), and two calls with `curl` to the stand-in itself, of which the one that
sends something always asks. Without a namespace it asks only for the shell commands, and with
`--triage.devin.commands.shell=off` only for the cluster ones. The page says **Test mode** while
the app is pointed at a stand-in on this Mac.

To see what a restrictive gateway does, start the stand-in with `FAKE_DEVIN_GATEWAY=1` (uploads and
playbooks answer 404, so the evidence goes as messages) and `FAKE_DEVIN_NO_PUSH=1` (the answer
carries a patch instead of a pull request). `FAKE_DEVIN_NO_PROGRESS=1` is a Devin that does not
report its plan, so only its messages say what it is doing. `FAKE_DEVIN_MAX_UPLOAD_KB=300` is a
connection that answers 413 to any larger upload, so a larger screenshot goes as a smaller copy.
The stand-in refuses a message of 30,000 characters or more as Devin does;
`FAKE_DEVIN_MAX_MESSAGE_CHARS` sets another limit. `FAKE_DEVIN_FAIL_MESSAGES=25` is a Devin
that is down for the first 25 messages, so evidence sent as messages does not arrive and the
session offers to send it again.

## What a stand-in cannot prove

Everything above runs in tests and against the stand-ins. Your first real triage is what proves it
against your Devin, your gateway and your cluster. Start with a non-production namespace, keep review
on, press **Run checks** and **Send a small test file** first, and watch for four things: that the
session starts, that Devin reads the evidence, that it uses a `triage-request` block when it
wants more, and that its plan shows in the chat while it works. The last one depends on your Devin
writing its structured output before the end, which the public API describes but a stand-in cannot
prove. If no plan shows, Devin's messages and the link to the session still do.
