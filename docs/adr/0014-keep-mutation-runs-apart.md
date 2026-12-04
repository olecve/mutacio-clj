# ADR 0014: Keep Mutation Runs Apart

## Status

Proposed, 2026-12-04

## Context

This record builds on the runs and workers in [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md), their protocol in
[ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md) and supervision in
[ADR 0013](0013-supervise-the-worker-jvms.md). The folder lock also applies to a run without workers.

Several runs can go on at the same time on one machine: from different sessions, terminals or agents, and from different
worktrees of the same project. A run never ends, uses or counts the workers of another run.

## Decision

Keep each worker in one run, allow one command in each project folder, and share cores through locks between runs. The
folder lock applies also without `--jobs`, needs no worker JVM and can ship first.

### Isolation between runs

- **A worker belongs to one run.** Each run makes a random run id and token. A worker gets them on its standard input,
  connects only to the port of its own run, and sends both in every message. The main JVM closes a connection, and drops
  a message, without its own run id and token. The main JVM ends a worker only through the `Process` object that it
  started, never by a search for processes by name or command line, and its shutdown hook ends only those. A worker that
  loses the connection to its run halts, so a run that dies leaves no worker behind.
- **One run in a folder.** A command takes a lock for the project folder as its first step, before the check for an
  applied mutant, `--apply` or `--restore`, the load of the namespaces and the cache. The lock file is outside the
  project, in the lock folder below, named by a hash of the canonical path of the project folder, so a project folder
  that cannot be written, and a run with its cache elsewhere or with no cache, work as now. A second command for the
  same folder stops at once, with exit code 2 and "Another mutacio run uses this folder. Wait for it, or run in another
  worktree." Two runs in one folder would share the cache, the logs of the workers and the file guard, and an `--apply`
  in the middle of a run would change the source under it. Runs in two worktrees have two folders, so they do not meet.
  This lock applies also without `--jobs`. A child JVM of `--jvm-per-target`, and a worker, is part of the run of its
  parent: it gets the run id and token, and takes no lock of the folder, since its parent holds it for the whole run. It
  also gets the process id of its parent, and halts when that process ends (`ProcessHandle/onExit`), so a parent that is
  killed with no shutdown hook, such as by `kill -9`, leaves no child at work in the folder after its lock is gone.
- **Core locks shared by all runs.** The runs of one user on one machine share the cores through lock files, one for
  each core the JVM sees (`availableProcessors`). Only workers take core locks. A run in one JVM, without `--jobs`,
  takes one core lock for itself. The main JVM of `--jobs` takes none, since it mostly waits for messages. Before it
  starts workers, a run takes at least one core lock in one step, so a run never holds a lock while it waits for
  another, and two runs cannot block each other. When no core lock is free, the run waits for one, up to a set time, and
  then starts one worker without a lock and says so, so a run never waits forever. `--jobs auto` takes at most half of
  the cores, as ADR 0011 says, and no more than the core locks that are free, at least one.
- **The lock folder.** It is `~/.cache/mutacio/locks/` followed by the host name, so runs on two machines with a shared
  home folder do not share core locks. The system property `mutacio.lock-dir` and the environment variable
  `MUTACIO_LOCK_DIR` set another folder, for example one that containers on one host share. The locks need a file system
  that supports `FileChannel/tryLock` between processes, such as a local disk. In one JVM, a single lock registry holds
  each lock file open once: `tryLock` throws `OverlappingFileLockException` for a lock that the same JVM holds, and
  closing a second channel to the same file can release a lock on some systems, so the registry counts a lock of its own
  JVM as taken without a second channel. The system releases the lock of a process that ends, also a crash.
- **The machine lock.** Next to the core locks is one more lock file, the machine lock. Every worker of every run holds
  it as a shared lock while it runs, also a worker that started without a core lock, and a run in one JVM holds it too.
  Shared locks do not block each other, so this costs nothing in a normal run. A process takes it as an exclusive lock
  only for the second run of a timeout, below, and the system gives that only when no other process holds it. While a
  run holds it exclusive, a worker that starts waits, and the wait ends with the second run, which its own timeout
  limits.
- **The second run of a timeout.** A mutant that timed out runs again in one worker of its run, after the run has ended
  its other workers. That worker takes the machine lock as an exclusive lock, so no other worker of any run, with or
  without a core lock, runs during it. It waits for that lock up to a set time. When that time passes, the outcome stays
  "timed out under load": it does not go to the cache, the report lists it apart, and the run gives exit code 2, so a
  timeout that load may have caused never counts as a confirmed one. Core locks do not see programs that are not mutacio
  runs, or JVMs that tests start, so the second run alone is the best that the run can do, and the report says this.

This is how a command gets its place on the machine, and how the second run of a timeout gets the machine to itself:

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
