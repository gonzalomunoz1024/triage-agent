---
name: Triage an OpenShift issue
description: Find why a workload is failing, from what the cluster shows down to the file and line
---
Goal: name the cause of a failing workload, with the evidence for it and where in the code it comes from.

1. Scope. Work out which cluster, project and workload this is about, from the request and from what was picked for the session. If the project cannot be told from either, ask once with ask_user.
2. State. `get pods -n <project> -o wide`. For everything that is not Running and Ready: `describe pod <pod>` and `get events -n <project> --sort-by=.lastTimestamp`.
3. Logs. `logs <pod> --tail 200`, and add `--previous` for a container that restarted. Name the container with `-c` when a pod has several. Quote the first error, not the last one: later errors are usually consequences.
4. What changed. `rollout history deployment/<name>`, the image tag that is running, and the age of the config maps. Never read secret values. A failure that began at a rollout points at that rollout.
5. Code. Find the repository of the workload: the session's picked repositories first, otherwise use_repo. Search for the exact error text, class name or config key from the log with `grep -rn`, and read around each hit. If the deployed tag or commit differs from the branch that is checked out, say so and read the deployed one (`git show <tag>:<path>`).
6. Confirm. Check the theory against a second piece of evidence: a config value, a commit, the state of what the workload depends on. Say what would prove it wrong.
7. Report. Call report_findings with the cause in one sentence, the location as path:line, the quoted evidence, the fix, your confidence, and what you could not check.

Rules:
- The cluster is read-only. Do not restart, scale, delete or edit anything.
- If a login has expired, say so and stop. Do not retry.
- Do not guess a file or line from memory. Give only what you read.
