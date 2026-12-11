---
id: MC-0106
title: "Spike: keep fresh worker JVMs warm under a supervisor"
status: Idea
labels: ["run", "spike"]
created_date: "2026-12-11"
updated_date: "2026-12-11"
milestone: m-0
references: []
dependencies: ["MC-0062", "MC-0105"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Each command starts its main JVM and loads targets and tests before checking whether a baseline is needed. On
cljs-patrol a run with nothing to do took about 5 to 6 s of wall time. Loading the 56 test namespaces took 2.7 s
(MC-0103). A short `-t` run took 7 s, most of it main's start and loading. Agents repeat such short runs often.

Under ADR 0019, baseline workers start only when a worker baseline must run. Cached outcomes and exact reuse start no
baseline worker. Warm workers can save their extra start and loading when a matching pool is ready. They cannot remove
main's start and loading. Saving that short-command cost needs a warm main JVM too, with a thin command client.

Run this spike immediately after MC-0105 ships and its first baseline measurements exist, before mutant work. Do not
wait for worker loading to dominate. The spike's measurements decide whether to build warm workers, a warm main JVM,
both, or neither. Parallel baselines are the chosen sequence, not a technical requirement for avoiding main's cost.

### Idea

Treat the workers as actors under a supervisor, as Erlang and Pekko do, and replace a worker instead of repairing it.

- One supervisor process for each worktree. It outlives a run and keeps a few **fresh** workers warm: JVM started,
  current targets and tests loaded, no test run yet.
- The main JVM asks the supervisor for N workers when a baseline must run. A matching warm pool avoids worker start and
  loading during that command. Main still pays its own start and loading.
- Also test a fresh warm main JVM under the supervisor. Then the command becomes a thin client. This is the path that
  can remove main's start and loading from short commands. Discard a leased main JVM after use, as with workers.
- After a run, its workers are discarded, never reused, so no state from tests or mutants carries over. The supervisor
  starts fresh ones in the background.
- When a file under the hashed paths changes, the warm workers hold old code. The supervisor replaces them in the
  background, while the user is still editing. There is no hot reload of changed namespaces.
- The supervisor stops after an idle time, so no JVM stays forever.

So each run still gets fresh JVMs loaded from the current files, as today. Only the wait moves out of the run. This is
safer than MC-0080's warm runner, which would reload changed code into a JVM that ran tests.

```mermaid
flowchart LR
  S[Supervisor, one per worktree] -->|keeps warm| P[(Fresh workers)]
  R[Run, a client] -->|lease N workers| S
  R -->|baseline jobs, mutants| W[Leased workers]
  W -->|after the run| X[Discard]
  E[Edit saved] -.->|warm workers are stale| S
  S -.->|start fresh ones in the background| P
```

### Questions for the spike

- Measure main and worker start, Clojure start and namespace loading separately. Compare complete command time for
  cached outcomes, exact reuse, short `-t` runs and full baselines after an edit, including `--jobs 4`. Compare cold
  commands, warm workers alone and a warm main JVM with a thin client. Record each time in whole ms in the EDN report
  (`CLAUDE.md`, "Timings").
- Use 5 runs per mode on the same machine and commit for each performance comparison. Compare medians. Count a gain only
  when it exceeds the larger of the two ranges (slowest minus fastest run) of the two modes. Keep all five times.
  Attribute worker savings only to commands that need workers.
- Should the supervisor keep a fresh warm main JVM too? Check whether the thin client removes the short-command cost.
  Include main's loaded state, memory, input validation and disposal in the comparison.
- Whether outcomes and records equal those of a cold run, on this repository and on cljs-patrol.
- How a run finds the supervisor and proves it belongs to the same worktree and run identity: a lock file and a socket
  in `.mutate-cache/`, as ADR 0012 and ADR 0014 describe.
- How the supervisor sees changed code: a check of the cache key at the start of each run, a file watcher, or both. A
  run must never use a worker loaded from older files.
- How many warm workers to keep, how much memory they hold, and how they count in the machine-wide core budget of
  MC-0068, since several agent sessions can run at once.
- When the supervisor stops: an idle time, the end of the session, or a command.
- What happens when the supervisor or a warm worker dies, or two runs ask at once.

### Done when

A short report in this task with the measurements and a recommendation: build it (with the decision in an ADR that
amends ADR 0019), change it, or drop it. The spike code stays on a branch.

### Related

ADR 0019 schedules this immediately after MC-0105 ships and its first measurements exist, before mutant work. The
spike's measurements decide whether to build it. It replaces the reload idea of MC-0080 and the sharing within one
worktree of MC-0073. Sharing workers between worktrees stays out of scope: they hold different code.

<!-- SECTION:DESCRIPTION:END -->
