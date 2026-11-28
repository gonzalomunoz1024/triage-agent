# Triage with Devin

Pick **Devin** in the agent menu of the prompt box. Devin is driven only through its API and works in its own
machines: it cannot run anything on your Mac, cannot reach your clusters, and can only clone the
GitHub repositories synced to its organization (and pull from Artifactory). So the app does the parts
that need your machine and your logins, and Devin does the diagnosis and the fix.

```
 You ─▶ Triage Agent (your Mac)                                  Devin (its own machines)
        1. oc, read-only, with your login ─▶ logs per container,
           events, describe, config maps ─┐
        2. git clone of any repo Devin    │
           cannot see, zipped            ─┼─▶ 3. upload (or send as  ─▶ 5. session: reads the
        4. your playbook, or one          │      messages)               evidence, clones the synced
           generated from the repos      ─┘                              repos, finds the cause,
        6. follows the session, relays your answers  ◀──────────────     opens a pull request
        7. runs the read-only oc commands Devin asks  ◀── "I need more: oc logs ..."
           for, once you approve, and answers        ──▶
```

The screen is laid out like the Copilot one: the work in the middle, and on the right the triages,
the **Devin checks**, and the same **Repositories** and **Clusters** panels.

## Devin and Copilot side by side

| | Copilot | Devin |
| --- | --- | --- |
| Where it runs | In VS Code on your Mac | In Devin's own machines, through its API |
| Is everything set up? | Checks card | Devin checks card (settings, sign-in, uploads, playbooks, oc, git) |
| Looking at the cluster | Calls the read-only `oc` tool itself | The app collects first, then runs the read-only `oc` commands Devin asks for |
| Before a command runs | Approve or Deny, or Auto-run | Approve or Decline, or run without asking inside the triage's namespace |
| Repositories | The repository workspace | The same workspace; a repository Devin cannot see is fetched and sent |
| Which model | Copilot model picker | Devin mode picker |
| Changing things | Shell commands on your Mac, with approval | Never on your Mac. Devin opens a pull request, or hands back a patch |
| Waiting on you | Tab title and approval card | Tab title, a count next to Devin in the agent menu, and the request card |
| Trying it with no account | Fake bridge, labelled Test mode | Stand-in Devin, labelled Test mode |

Two differences are on purpose. Devin cannot run a command on your Mac, so there is no shell tool
for it. And Devin's API has no streaming, so its messages arrive every few seconds instead of word
by word.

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
   - with nothing named: the unhealthy pods, or a sample of running ones when nothing looks wrong.
     With something named, other unhealthy pods in the namespace are added too, because the cause is
     often a dependency;
   - the config maps the workloads read (credentials masked), warning events and all recent events,
     what else runs in the namespace, services, endpoints, routes, autoscalers, network policies,
     quotas, and CPU and memory per container where the cluster reports them.

   The files are zipped as `triage-evidence.zip` with a `MANIFEST.md` that says what each file is,
   which command made it, and **what the app noticed** (for example "redis-0: not ready, 7 restarts;
   last exit: OOMKilled"). Devin is told these are observations to check, not conclusions.
2. **Environment.** When the deploy repository is in the repository workspace, the form lists its
   environments from `k8s-cd/releases/<group>/<env>/<infra>/values.yaml`. Picking one fills in the
   namespace and the cluster login, and tells Devin which values file belongs to the environment.
3. **Repositories Devin cannot see.** Untick *Devin has this repository synced* (the usual case for
   a `-cd` repository) and the app clones that branch with your own git login, or uses a local
   checkout you point it at. It zips the files without `.git`, build output, dependencies, keystores
   and private keys, masks credentials, and adds a `PACKAGING.md` listing what was left out. A large
   repository is split into parts that each fit one upload.
4. **Review.** By default the app stops here: nothing has left your Mac. Open any file from the page
   to see exactly what Devin will get, then press **Send to Devin**. A namespace, cluster login or
   environment that looks like production **always** stops for review, whatever the form says.
5. **Playbook.** Use your own playbook, or let the app write one for these repositories. A generated
   playbook is saved in Devin once and reused. If playbooks cannot be saved through your connection,
   the text goes into the prompt instead.
6. **Session.** The app creates a session with the prompt, the synced repositories, the attachments,
   the playbook, tags, the Devin mode and spending cap you chose, and a structured-output schema
   (summary, root cause, category, confidence, evidence, fix, pull request, patch, how it was checked).
7. **More from the cluster.** Devin is told how to ask for more: a message with a fenced block
   labelled `triage-request` holding one `oc` command per line. The page shows the request with each
   command checked against the read-only policy. **Approve** runs the allowed ones here and sends the
   output back; **Decline** tells Devin to carry on. A command that is not allowed (reading a secret,
   `exec`, any change) is never run, and Devin is told why. You can also send output yourself under
   *Send more yourself*. Turn on *run without asking* and requests that stay inside the triage's own
   namespace and cluster run by themselves; another namespace or cluster still asks, and production
   always asks.
8. **Following it.** The page shows Devin's messages, when it is waiting for you, the diagnosis with
   its confidence, and the pull request. When Devin could not push a change (a repository it cannot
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
  (`inline-max-chars`, 300,000 by default). The end of a long log is kept, because the crash is
  there. Repository files follow as text. Screenshots cannot be sent this way.
- **No playbooks:** the playbook text goes into the prompt.
- **Listing sessions not routed:** the connection check uses another authenticated call.
- **Session options refused** (tags, spending cap, mode): the session is started again without them.

## What never leaves your Mac

- Anything, until you press **Send to Devin**, when review is on (the default, and always for production).
- Secrets: the `oc` policy refuses to read them, and Devin's requests for them are refused.
- Credentials found in output and repository files: tokens, passwords, keys and connection strings
  are replaced with `[redacted]`. Private keys, keystores and `.env` files are left out of a
  repository archive altogether.
- Whatever your own `redact-patterns` match (customer or account numbers, for example).

Redaction recognises credentials, not business data. Logs can hold customer data no pattern knows
about, which is why the review step exists. Check your firm's rules for what may be sent to Devin.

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
| `POST /v1/devin/triages/{id}/messages` | Message Devin (`{"message": "..."}`) |
| `POST /v1/devin/triages/{id}/requests/{requestId}/approve` | Run what Devin asked for and send the output |
| `POST /v1/devin/triages/{id}/requests/{requestId}/decline` | Tell Devin the request was declined |
| `POST /v1/devin/triages/{id}/collect` | Run your own read-only commands and send the output (`{"commands": ["oc get hpa"]}`) |
| `POST /v1/devin/triages/{id}/auto-collect` | Turn running without asking on or off (`{"enabled": true}`) |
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

Use namespace `demo` and `checkout` under *What to look at*. The stand-in reads the evidence, asks
the app for more from the cluster (one of its three commands reads a secret and is refused), asks
you one question, and finishes with a diagnosis and a pull request link after your answer. The page
says **Test mode** while the app is pointed at a stand-in on this Mac.

To see what a restrictive gateway does, start the stand-in with `FAKE_DEVIN_GATEWAY=1` (uploads and
playbooks answer 404, so the evidence goes as messages) and `FAKE_DEVIN_NO_PUSH=1` (the answer
carries a patch instead of a pull request).

## What a stand-in cannot prove

Everything above runs in tests and against the stand-ins. Your first real triage is what proves it
against your Devin, your gateway and your cluster. Start with a non-production namespace, keep review
on, press **Run checks** and **Send a small test file** first, and watch for three things: that the
session starts, that Devin reads the evidence, and that it uses a `triage-request` block when it
wants more.
