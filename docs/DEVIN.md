# Triage with Devin

Pick **Devin** at the top of the page. Devin is driven only through its API and works in its own
machines: it cannot run anything on your Mac, cannot reach your clusters, and can only clone the
GitHub repositories synced to its organization (and pull from Artifactory). So the app does the parts
that need your machine and your logins, and Devin does the diagnosis and the fix.

```
 You ─▶ Triage Agent (your Mac)                                  Devin (its own machines)
        1. oc, read-only, with your login ─▶ logs, events,
           describe, rollout history  ─┐
        2. git clone of any repo Devin │
           cannot see, zipped         ─┼─▶ 3. upload as attachments ─▶ 5. session: reads the
        4. your playbook, or one       │                                 evidence, clones the synced
           generated from the repos   ─┘                                 repos, finds the cause,
        6. follows the session, relays your answers  ◀──────────────     opens a pull request
```

## What happens in a triage

1. **Evidence.** For the namespace (and deployment or label selector) you name, the app runs the same
   read-only `oc` tool Copilot uses, with your own login: the deployment, `describe`, rollout history,
   pods, the logs of the chosen pods (and of the previous run of any container that restarted),
   events, and the names of services, routes, autoscalers and config maps. Every command passes the
   read-only allowlist, and every output is redacted before it is written. The files are zipped as
   `triage-evidence.zip` with a `MANIFEST.md` that says what each file is and which command made it.
2. **Repositories Devin cannot see.** Untick *Devin has this repository synced* on a repository (the
   usual case for a `-cd` repository) and the app clones that branch with your own git login
   (Keychain, SSH agent or `gh`; it never asks for a token), or uses a local checkout you point it at.
   It zips the files without `.git`, build output, dependencies, keystores and private keys, masks
   credentials in text files, and adds a `PACKAGING.md` listing what was left out.
3. **Review.** By default the app stops here: nothing has left your Mac. Open any file from the page to
   see exactly what Devin will get, then press **Send to Devin**.
4. **Playbook.** Use your own playbook (pick it from the list or paste its id), or let the app write
   one for these repositories, the Devin counterpart of the instructions the app gives Copilot: how to
   read the evidence, when to look in the deploy repository versus the code repository, how to render
   the chart, and what not to do. You can read and edit it before sending. A generated playbook is
   saved in Devin once and reused for the same repositories. Devin is moving playbooks to Skills; if
   your organization cannot create playbooks through the API, the text goes into the prompt instead,
   so the session is guided the same way.
5. **Session.** The app creates a session with the prompt, the synced repositories, the attachments, the
   playbook, tags (`triage-agent` and the triage id), an optional spending cap, and a structured-output
   schema (summary, root cause, category, confidence, evidence, fix, pull request, how it was checked).
6. **Following it.** The page shows Devin's messages as they arrive, when it is waiting for you (reply
   on the page or in Devin), the diagnosis with its confidence, and the pull request. You can stop
   the session, and a message wakes a session that went to sleep.

Triages are saved under `~/.triage-agent/devin/triages/` (only you can read them). Close the app while
Devin works and the app picks the session up again when it starts.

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

# Where owner/name repositories are cloned from when Devin cannot see them
triage.devin.git.base-url=https://<your-github-host>

# Optional
#triage.devin.max-acu-limit=20
#triage.devin.evidence.log-tail-lines=1000
#triage.devin.request-timeout=30s
```

The Devin panel on the page says whether the settings are complete and whether an authenticated call
worked. Every call has a 30 second timeout; reads are retried on network errors, 429 and 5xx; a
session or message is never sent twice.

## Endpoints

| Endpoint | Purpose |
| --- | --- |
| `GET /v1/devin/status?check=true` | Settings complete, and whether Devin accepted a call |
| `GET /v1/devin/playbooks` | The organization's playbooks |
| `POST /v1/devin/playbooks/preview` | The playbook the app would generate for `repos` |
| `POST /v1/devin/triages` | Start a triage (returns at once; work continues in the background) |
| `GET /v1/devin/triages`, `GET /v1/devin/triages/{id}` | Triages |
| `GET /v1/devin/triages/{id}/events` | Server-sent events: the triage on every change |
| `POST /v1/devin/triages/{id}/launch` | Send a triage that stopped for review |
| `POST /v1/devin/triages/{id}/messages` | Message Devin (`{"message": "..."}`) |
| `POST /v1/devin/triages/{id}/cancel` | Stop gathering, or end the Devin session |
| `POST /v1/devin/triages/{id}/refresh` | Check the session again after lost access |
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

Use namespace `demo` and deployment `checkout`. The fake session reads the evidence, asks you one
question, and finishes with a diagnosis and a pull request link after your answer.
