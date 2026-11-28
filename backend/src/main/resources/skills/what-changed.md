---
name: What changed
description: Line up recent rollouts, config changes and commits against the time a problem started
---
Goal: a short timeline of what changed before the problem started, and the change most likely to be responsible.

1. When. Establish when it started: the first error in the logs, the first failing event, or what the user says. Use ask_user if nothing dates it.
2. Cluster side. `rollout history deployment/<name>`, `get replicasets -o wide` with their ages and images, `get events --sort-by=.lastTimestamp`, and the config maps with their creation times. Note each change with its time.
3. Code side. In the workload's repository: `git log --since=<a few days before> --date=iso --stat`. When the image tag before and after are known, `git diff <before>..<after> --stat`, then read the files that matter.
4. Config side. If deployment config lives in a repository of its own, read its log for the same days.
5. Line everything up in time order. The change closest before the first error is the first suspect: read its diff and say whether it can produce the error that was seen.
6. Report. Call report_findings with the timeline as evidence, the suspect change (commit, file and line), your confidence, and what was not checked.

Rules:
- Times from the cluster are UTC. Say which time zone every time is in.
- A change that happened after the first error is not the cause. Leave it out of the suspects.
