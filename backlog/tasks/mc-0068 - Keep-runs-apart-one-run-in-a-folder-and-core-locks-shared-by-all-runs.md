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

Build the guarantees of [ADR 0014](../../docs/adr/0014-keep-mutation-runs-apart.md) with file locks. The ADR states what
the runs guarantee; this task settles how, in code, with a test for each case below.

1. **One command in a folder.** The first step of each command, also `--apply` and `--restore`. Can ship first, with no
   worker JVM.
2. **The lock folder and a registry in each JVM.** `~/.cache/mutacio/locks/<host>/`, or `mutacio.lock-dir` or
   `MUTACIO_LOCK_DIR`.
3. **The budget of cores.** One lock for each core the JVM sees. `--jobs auto` takes at most half of the cores and no
   more than the free share, at least one.
4. **The machine lock and the second run of a timeout.**
5. **A worker belongs to one run**, with MC-0062 and MC-0063, checked here with two runs at the same time.

### Cases the code and its tests must handle

Found by three review rounds of ADR 0014:

- **No deadlock.** On one core, a run with `--jobs` must start a worker: the main JVM of `--jobs` takes no share of the
  cores. Two runs on two cores must not each hold one lock while they wait for another: take what a run needs in one
  step.
- **Bounded waits.** A run that finds no free core waits up to a set time, then starts one worker without a lock and
  says so. A wait for a lock is its own phase, not part of the start or load deadline of ADR 0013, so a worker that
  waits behind a long second run of another run does not count as one that failed to start.
- **Children keep the folder taken.** A child of `--jvm-per-target` or a worker takes no second folder lock, but the
  folder must stay taken until the last process of the run ended. Watching the parent with `ProcessHandle/onExit` alone
  leaves a gap after `kill -9`, since the system releases the parent's lock before the child sees the end: a suspended
  child shows it. Each process of a run must hold something that a new command checks, such as a shared lock that every
  process of the run holds on a second folder file, which a new command must get as exclusive. Test: suspend a child,
  kill its parent, start a command, resume the child.
- **`--apply` and `--restore`** take the folder lock before they read or write anything.
- **Locks within one JVM.** `tryLock` throws `OverlappingFileLockException` for a lock that the same JVM holds, also a
  second shared one, and closing a second channel to a file can release a lock on some systems. So one registry in each
  JVM holds each file open once: an exclusive lock that the JVM holds counts as taken, and the shared machine lock keeps
  a count of its holders in the JVM. Tests: contention in one JVM and from another process; two runs in different
  folders in one JVM that both hold the shared machine lock.
- **No upgrade of a lock.** A Java file lock cannot change from shared to exclusive. The worker of a second run of a
  timeout stops its tests, releases its shared machine lock, and then tries for the exclusive one within the limit.
  Test: a second run that succeeds, from a normal worker with a shared lock.
- **The second run is alone, or its outcome stays open.** Every worker of every run holds the machine lock as shared,
  also one with no core lock. Tests: a second run that cannot be alone keeps "timed out under load", no cache, exit 2; a
  worker of another run that starts during a second run waits.
- **Nothing in the project.** The folder lock is named by a hash of the canonical project path, in the lock folder.
  Test: a project folder that cannot be written.
- **The lock folder.** Per host, so a shared home folder does not join two machines. Needs `FileChannel` locks between
  processes, such as on a local disk.

<!-- SECTION:DESCRIPTION:END -->
