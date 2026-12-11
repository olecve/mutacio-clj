# ADR 0014: Keep Mutation Runs Apart

## Status

Proposed, 2026-12-04

2026-12-11: MC-0068 part 1 implements folder exclusion. The parent holds an exclusive owner lock, and each process holds
a shared liveness lock on a second file. A new command must take both files exclusively. Children thus keep the folder
taken after `kill -9` of the parent, until the last child ends. This replaces the parent-only mechanism described below.
Core locks, shared machine access and exclusive retry remain proposed.

## Context

This record builds on the runs and workers in [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md), their protocol in
[ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md) and supervision in
[ADR 0013](0013-supervise-the-worker-jvms.md). The folder lock also applies to a run without workers.

Several runs can go on at the same time on one machine: from different sessions, terminals or agents, and from different
worktrees of the same project. A run never ends, uses or counts the workers of another run.

## Decision

Each run gives the guarantees below, and keeps them with file locks in a lock folder of its own, outside the project.
This record states what the runs guarantee. MC-0068 holds the mechanics of the locks and the cases that tests must
cover, since they depend on how the JDK and the system treat file locks, and are best settled in code.

### Guarantees

- **A worker belongs to one run.** Each run makes a random run id and token. A worker gets them on its standard input,
  connects only to the port of its own run, and sends both in every message. The main JVM closes a connection, and drops
  a message, without its own run id and token. The main JVM ends a worker only through the `Process` object that it
  started, never by a search for processes by name or command line. A worker that loses its run halts, so a run that
  dies leaves no worker behind.
- **One command in a project folder.** As its first step, before the check for an applied mutant, `--apply`,
  `--restore`, the load of the namespaces and the cache, a command makes sure that no other command works in the same
  project folder. A second command for the folder stops at once, with exit code 2 and "Another mutacio run uses this
  folder. Wait for it, or run in another worktree." This covers every process of a run: its children of
  `--jvm-per-target` and its workers keep the folder taken until they all ended, also when the parent is killed with no
  shutdown hook. Two runs in one folder would share the cache, the logs of the workers and the file guard, and an
  `--apply` in the middle of a run would change the source under it. Runs in two worktrees have two folders, so they do
  not meet. This applies also without `--jobs`, needs no worker JVM, and can ship first. Nothing is written in the
  project for it, so a project folder that cannot be written, and a run with its cache elsewhere or with no cache, work
  as now.
- **One budget of cores for all runs.** The runs of one user on one machine share the cores the JVM sees. Workers of all
  runs together use no more of them, and a run in one JVM counts as one. `--jobs auto` takes at most half of the cores,
  as ADR 0011 says, and no more than the share that is free, at least one. Two runs cannot block each other while they
  wait for cores.
- **No wait is without end.** Each wait for a free core, or for the machine to itself, has a set limit. When the limit
  passes, the run goes on with one worker and says so, or keeps the outcome as below. A wait for a lock is a phase of
  its own: it does not count against the deadlines of [ADR 0013](0013-supervise-the-worker-jvms.md), so a worker that
  waits behind another run is not a worker that failed to start.
- **The second run of a timeout is alone, or its outcome stays open.** A mutant that timed out runs again in one worker
  of its run, after the run has ended its other workers, while no worker of any run, with or without a share of the
  cores, runs. When the run cannot have the machine to itself within the limit, the outcome stays "timed out under
  load": it does not go to the cache, the report lists it apart, and the run gives exit code 2, so a timeout that load
  may have caused never counts as a confirmed one. The locks do not see programs that are not mutacio runs, or JVMs that
  tests start, so the second run alone is the best that the run can do, and the report says this.

### The means

The locks live in `~/.cache/mutacio/locks/` followed by the host name, so runs on two machines with a shared home folder
do not share them. The system property `mutacio.lock-dir` and the environment variable `MUTACIO_LOCK_DIR` set another
folder, for example one that containers on one host share. They need a file system that supports `FileChannel` locks
between processes, such as a local disk. The system releases the lock of a process that ends, also a crash, so a run
that dies keeps no lock. A lock for the project folder is named by a hash of its canonical path. One lock for each core
keeps the budget of cores, and one machine lock, shared while workers run and exclusive for the second run of a timeout,
keeps that run alone.

These are the steps of a command, from its place on the machine to the second run of a timeout:

```mermaid
flowchart TD
  A["A command starts: a run, --apply or --restore"] --> B{"Is the lock of the project folder free?"}
  B -- no --> B1["Stop: another run uses this folder, exit code 2"]
  B -- yes --> C["Take the folder lock for the whole run"]
  C --> D{"With --jobs?"}
  D -- no --> E["Take one core lock, or wait up to the set time, then run without one"]
  D -- yes --> F{"Is at least one core lock free?"}
  F -- yes --> G["Take the free core locks in one step, up to N, and start a worker for each"]
  F -- no --> H{"Did the set time pass?"}
  H -- no --> F
  H -- yes --> I["Start one worker without a core lock, and say so"]
  G --> J["Run the batches"]
  I --> J
  E --> J
  J --> K{"Did a mutant time out?"}
  K -- no --> Z["End: release every lock"]
  K -- yes --> L["End the other workers of the run"]
  L --> M{"Can the worker take the machine lock as exclusive?"}
  M -- yes --> N["Run the mutant again in the one worker, no other worker runs, and keep the new outcome"]
  M -- no --> O{"Did the set time pass?"}
  O -- no --> M
  O -- yes --> P["Keep the outcome timed out under load: no cache, listed apart, exit code 2"]
  N --> Z
  P --> Z
```

## Options

### A folder lock and core locks shared by all runs (chosen)

- Good, because two mutacio commands cannot change the same cache, worker logs or source files during a run.
- Good, because runs in different worktrees share the cores without talking to each other.
- Good, because the system releases locks when a process ends, also after a crash.
- Bad, because the lock folder needs a file system that supports locks between processes.
- Bad, because a run can wait for cores, and locks cannot see other programs or JVMs that tests start.

### Let each run use the machine without shared locks (rejected)

- Good, because a command starts without a lock folder or a wait for cores.
- Bad, because commands in one folder share the cache, logs and file guard, and an `--apply` changes the source under a
  run.
- Bad, because each `--jobs auto` run counts the same cores as free. Load can turn survivors into timeouts.

### Let runs talk to each other and share worker JVMs (deferred)

- Good, because runs could change their shares as runs start and end, and could reuse warm workers of the same project.
- Bad, because a shared worker must be clean between runs and must reject a worktree with other code.
- Bad, because runs need discovery, trust and a rule for their shares, or a daemon.

MC-0073 records this idea for after milestone `m-0`. Measure how often runs overlap and the cost of starting and loading
workers first. It needs an ADR of its own if it is pursued.

## Consequences

- Two commands for the same folder no longer both start, also `--apply` or `--restore` during a run: the second one
  stops. Runs in different worktrees, and their workers, share the cores but nothing else.
- The folder lock precedes every command's checks, loads and cache access, also without `--jobs`.
- A child JVM or worker takes no folder lock. Its parent holds the lock for the whole run.
- A second run that cannot get the cores to itself leaves a timeout unconfirmed, uncached and listed apart, with exit
  code 2.
- Core locks are the best limit the runner can give. They do not account for programs outside mutacio or JVMs that tests
  start.

## Confirmation

- A second run and an `--apply` stop with exit code 2 while a run holds the folder lock, also without `--jobs`.
- A project folder that cannot be written still runs, and `--jvm-per-target` runs two targets under its parent's lock.
- Contention in one JVM and from another process counts a held lock as taken, without opening a second channel in one
  JVM.
- Tests cover one core with `--jobs`, two runs on two cores, and a wait that ends at its limit.
- A second run of a timeout that cannot be alone stays "timed out under load", goes to no cache and gives exit code 2.
- Two runs at the same time accept only their own run id and token and end only their own workers.

## Implementation

1. One run in a folder, which can ship before the worker steps, and core locks shared by all runs (MC-0068). Add the
   lock folder and the single registry in each JVM. Apply the core locks to the second run of a timeout. Test
   contention, the wait limits, child JVMs and two concurrent runs.

Worker ownership goes with MC-0062 in [ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md) and MC-0063 in
[ADR 0013](0013-supervise-the-worker-jvms.md). MC-0068 checks it with two runs at the same time. MC-0073 is a later
idea, outside milestone `m-0`.

## Revisit when

- Runs overlap often enough that the first run keeps cores while later runs wait. Measure whether changing shares would
  help (MC-0073).
- Starting and loading worker JVMs takes enough time to justify sharing warm workers of the same project (MC-0073).
- A supported file system cannot provide `FileChannel/tryLock` between processes.
- Programs outside mutacio cause timeouts even when a run holds all core locks.

## More Information

- The task:
  [MC-0068](../../backlog/tasks/mc-0068%20-%20Keep-runs-apart-one-run-in-a-folder-and-core-locks-shared-by-all-runs.md).
- The later idea: [MC-0073](../../backlog/tasks/mc-0073%20-%20Let-runs-talk-to-each-other-and-share-worker-JVMs.md).
- The lock rules before this record:
  [the proposal with the lock registry, child JVMs and timeout checks](https://github.com/olecve/mutacio-clj/blob/0b19a95258c67e15a0be227fa27dc55a7c6cd343/docs/adr/0011-run-mutants-in-parallel-worker-jvms.md#isolation-between-runs).
