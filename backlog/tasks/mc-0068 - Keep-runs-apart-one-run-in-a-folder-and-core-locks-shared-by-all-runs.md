---
id: MC-0068
title: "Keep runs apart: one run in a folder, and core locks shared by all runs"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: []
created_date: "2026-12-03"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Several runs go on at the same time on one machine: from Claude and Codex sessions, terminals and CI, and from different
worktrees of the same project. On 2026-12-03, runs of this repository and of a consumer project ran together, and a run
of this repository was timed while another one ran. Two runs in one folder share the cache, the logs and the file guard,
and stop each other. With `--jobs auto`, each run takes half of the cores as if the machine were free, so three runs
take 1.5 times the cores, their tests slow down, and survivors can turn into timeouts.

### Fix

As [ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md), "Isolation between runs", decides:

1. **One run in a folder.** The first step of each command, also `--apply` and `--restore`, takes a lock named by a hash
   of the canonical project path, in the lock folder, not in the project. A second command for the same folder stops
   with exit code 2 and a message to wait or use another worktree. A child JVM of `--jvm-per-target` gets the run id and
   token and takes no lock. This step needs no worker JVM and can ship first. Tests: a second run, and an `--apply`,
   while a run holds the lock; a project folder that cannot be written; `--jvm-per-target` with two targets.
2. **The lock folder and registry.** `~/.cache/mutacio/locks/<host>/`, or `mutacio.lock-dir` or `MUTACIO_LOCK_DIR`. One
   registry in each JVM holds each lock file open once, and counts a lock of its own JVM as taken. Tests: contention in
   one JVM and from another process.
3. **Core locks.** One for each core the JVM sees. Only workers take them, and a run in one JVM takes one. A run takes
   at least one in one step, waits up to a set time, then starts one worker without a lock and says so. `--jobs auto`
   takes the free ones, at least one. Tests: one core with `--jobs`, two runs on two cores, a wait that ends.
4. **The second run of a timeout.** In a worker with the run's only core lock, after the other workers released theirs,
   waiting up to a set time for no other run to hold a core lock. When the time passes, the outcome stays "timed out
   under load", goes to no cache, and the run exits 2. Test: a second run that cannot be alone.
5. **A worker belongs to one run**, with the run id and token in every message, and is ended only through its own
   `Process` object. This part goes with MC-0062 and MC-0063, and this task checks it with two runs at the same time.

<!-- SECTION:DESCRIPTION:END -->
