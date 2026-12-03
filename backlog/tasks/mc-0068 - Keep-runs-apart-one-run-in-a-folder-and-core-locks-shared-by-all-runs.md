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

1. **One run in a folder.** A lock on `.mutate-cache/run.lock` (`FileChannel/tryLock`), taken before the cache is read.
   A second run in the same folder stops with exit code 2 and a message that says to wait or to use another worktree.
   This step needs no worker JVM and can ship first. A test starts a second run while the first holds the lock.
2. **Core locks.** One lock file for each core in `~/.cache/mutacio/cores/`. A run takes one for the main JVM and one
   for each worker. With none free, it starts fewer workers, or waits. `--jobs auto` takes no more than the free core
   locks. The second run of a timed-out mutant waits until its run holds the only core lock in use, or a set time
   passes. Tests use a folder of their own for the core locks.
3. **A worker belongs to one run**, with the run id and token in every message, and is ended only through its own
   `Process` object. This part goes with MC-0062 and MC-0063, and this task checks it with two runs at the same time.

<!-- SECTION:DESCRIPTION:END -->
