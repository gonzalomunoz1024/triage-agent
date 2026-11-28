---
name: Reproduce an issue
description: Rebuild a reported failure on this machine as a failing test or command, without touching the cluster
---
Goal: a test or command that fails for the same reason as the reported issue, so that a fix can be proven.

1. Pin the report down: the exact error, the input that triggers it, and the version that is deployed (image tag or commit). Use ask_user for what is missing and cannot be found.
2. Get the code at that version. Call use_repo, then look at the deployed tag or commit, not at a newer branch. If switching would lose uncommitted changes, stop and say so.
3. Find the smallest way in: a test that already exists next to the failing code, else a new test, else one command (a unit of the CLI, or a request against a locally started service).
4. Write the reproduction in the repository's own test framework when it has one. Keep it minimal: one input, one assertion on the reported error.
5. Run it and show the output. It must fail with the reported error, not with a setup problem. If it passes, the theory is wrong: say so and go back to the evidence.
6. Report. Call report_findings with how to run the reproduction, the file and line that fails, and what a fix has to change. Say plainly when the issue could not be reproduced, and what was tried.

Rules:
- Nothing runs against the cluster except read-only oc commands.
- Building and running tests are shell commands: they wait for approval unless auto-run is on.
- Leave new files uncommitted and say where they are. Do not commit or push.
