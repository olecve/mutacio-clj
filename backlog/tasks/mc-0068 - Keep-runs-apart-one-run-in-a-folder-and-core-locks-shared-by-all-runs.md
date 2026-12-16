---
id: MC-0068
title: "Keep runs apart: one run in a folder, and core locks shared by all runs"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: []
created_date: "2026-12-03"
updated_date: "2026-12-16"
references: ["https://github.com/olecve/mutacio-clj/pull/60"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Concurrent commands in one project folder share files, caches and guards. Runs in different worktrees also share machine
cores, including several agent sessions. Parallel baselines need exclusion and resource limits before parallel mutants
ship.

### Fix

Implement ADR 0014's guarantees in three parts. Apply
[ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md) to baseline workers too.

1. **Folder exclusion now.** Before checks, loads, cache access, `--apply` or `--restore`, take canonical-folder
   exclusion. Store locks outside the project, in `~/.cache/mutacio/locks/<host>/`, with the existing
   property/environment overrides. Keep one channel per lock file in each JVM's registry. A read-only project and an
   external or absent cache must work.
2. **Core and shared machine locks with parallel workers.** Main holds its own serial core share and shared machine
   access from start to end, also on exact reuse, which starts no worker. Each worker takes an extra share and shared
   machine access. Main retains its allocation while workers run and after they stop. No lock is released or acquired
   again at the handoff to serial plan checks and mutants. Acquire available worker cores in one step. Never retain a
   partial worker allocation while waiting for more. Bound waits and time them separately. After a bounded core wait,
   main or one worker may proceed without a core lock and report that fallback. Shared machine access remains required.
   If its bounded wait expires, stop setup with exit 2. This also permits one-core startup while main holds its share.
   Later, `--jobs auto` counts main within the half-core budget. Do not add worker sharing.
3. **Exclusive machine access for mutant timeout retry later.** Finish this part with MC-0077 and MC-0016. End the other
   workers, stop tests and release the retry worker's shared lock before requesting exclusive access. Java locks cannot
   upgrade. If access times out, keep the timeout unconfirmed, uncached and exit 2.

Children must keep the folder unavailable until the last process ends, including baseline-only workers. A parent-only
lock and `ProcessHandle/onExit` leave a gap after `kill -9` of the parent. Use child-held liveness that a new command
checks, including a suspended child. Do not require a second exclusive folder lock from an authenticated child.

Main and every active baseline or mutant worker hold shared machine access, also with no core lock. Main's retained
share blocks another run's exclusive retry throughout worker shutdown, serial plan checks and mutants. The later
exclusive retry within this run must stop main's test work and release its shared machine access too. A worker belongs
to one run and only that run ends it through its own `Process` object. Cross-run cores are shared through locks. Worker
JVMs remain private to a run.

### Acceptance checks

- [x] A second run, `--apply` and `--restore` fail before project or cache work in the same canonical folder. Separate
      worktrees can run together. A read-only project works with locks outside it.
- [x] Suspend a child, kill its parent, start a second command, then resume the child. The folder remains unavailable
      until all original processes end, for baseline workers and `--jvm-per-target` children.
- [x] Same-JVM and cross-process contention see held locks as taken. Never open a second channel that can release a held
      lock. Two runs in different folders in one JVM can share a counted machine lock.
- [x] One-core worker startup has no deadlock. Two runs on two cores do not each retain partial allocations while
      waiting.
- [x] Bounded waits keep lock time outside start, load and test deadlines. Baseline workers count toward the shared
      budget.
- [x] A no-core-lock main or baseline worker still blocks an exclusive retry. A process starting during that retry
      waits. If shared access remains unavailable at its deadline, setup stops with exit 2.
- [x] Another run requests exclusive access during baseline-worker shutdown and during exact reuse. Main retains its
      serial share and shared access until its plan checks and mutants end. Exact reuse starts no worker.
- [ ] Later exclusive retry releases shared access first. Failure to obtain exclusive access leaves an uncached timeout
      and exit 2.
- [x] Two runs accept only their own authenticated identities and end only their own processes.
- [x] Record folder/core/machine wait and acquisition times in whole milliseconds in reports. Test supported local file
      locks, per-host separation and configured lock folders.

### Changes 2026-12-11

ADR 0019 replaces the historical no-main-share rule below for baseline-first delivery. Main retains its serial share
throughout this release. Each baseline worker adds a share.

Split delivery into folder exclusion now, core/shared machine access with parallel baselines, and exclusive retry with
parallel mutants. MC-0105 needs the first two parts. It does not wait for MC-0077's retry path. Baseline workers count
in the core budget and parent-death liveness tests. The original review cases remain below.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes, 2026-12-16

Implemented part 2 and baseline-child liveness. Main keeps its own core share and shared machine access through the
whole command, including exact reuse, worker shutdown, serial plan checks and mutants. Each worker reserves additional
cores in one probe. No partial allocation is kept while waiting. After a bounded core wait, work may proceed without a
core lock and reports that fallback. Shared machine access remains required and its failed wait stops setup with exit 2.
Core and machine waits default to 10000 ms and have separate report fields. Programmatic limits make tests short.

Core reservations use a shared lease after an exclusive probe. Only the owning child joins that lease. It survives
parent death, as folder liveness already does. All files use the existing per-JVM channel registry and the configured
per-host lock directory. Per-target and replacement children now receive that resolved directory too; inheriting only
the folder identity was insufficient for shared machine locks. Main and worker reservations are held independently.
Exact reuse starts no worker. No `--jobs auto`, worker sharing or exclusive retry was added. Part 3 stays open.

Verification: isolated in-JVM tests cover counted holders, exclusive probes, one-core fallback, two-core requests,
allocation errors, deadline boundaries, required machine access and retained main ownership through worker shutdown and
exact reuse. A real file-lock child tests cross-process core contention and shared machine access. A suspended baseline
child test uses STOP, parent death and CONT; this socket test must run outside the sandbox. Thirty-five hand-selected
faults each failed their named fast test and were undone, with source restoration checked. Final checks:
`clojure -M:test` ran 935 tests and 4,125 assertions. Its 10 failures and 16 errors are confined to socket-dependent
tests blocked by the sandbox's loopback bind denial (`Operation not permitted`); those cases need an outside-sandbox
run. The in-JVM, file-lock and other tests passed. `clojure -M:cljfmt check src test test-projects` passed.
`clojure -M:clj-kondo --lint src test test-projects` reported zero errors and warnings.
`npm exec --yes prettier@3.9.9 -- --check "**/*.md"` passed. No local mutation check was run; CI runs it.

### Review fixes, 2026-12-16

Verified all three review findings. Added an exclusive `cores.lock` gate around each allocation probe and its switch to
shared leases. A busy gate uses the bounded core wait; a lost switch releases that core and continues. No gate stays
held while waiting or running. The per-JVM registry still opens each held file once.

Per-target and stuck-mutant replacement children now receive and join the parent's serial core paths beside its folder
identity. They keep their own shared machine access and retain the core until process exit, including after parent
death. An empty inherited list neither allocates nor waits for a core and emits no second fallback message. Baseline
workers retain their extra reservation acquired by main.

Queue-driver reply waits start after synchronous sends and drain before the next synchronous command. Real workers keep
deadlines from dispatch and the shared load deadline. Updated the reply-wait docstring and the reference.

Tests force another probe into the lock-switch gap in this JVM and across processes, cover busy-gate fallback and
lost-switch cleanup, and check inherited and empty reservations. The existing parent-death process test now checks core
retention too. Fake-clock queue tests make loads, jobs and stops exceed their reply allowance. Main tests already use
private lock folders; socket-worker project tests use private folders and short waits. The file-lock child helper now
passes the configured lock directory. No new skip marker was added.

Verification: the changed namespaces passed 352 tests and 1,745 assertions with four cores and one runner reservation.
The full suite used the same setup and ran 947 tests and 4,193 assertions. Its 10 failures and 16 errors are confined to
23 socket-dependent tests blocked by the sandbox's loopback denial (`Operation not permitted`). File-lock process tests
passed, including the forced switch gap and child core retention after parent death. The full-suite output had no
unexpected core fallback message. Each of 29 hand-selected faults failed its named fast test; source bytes stayed
unchanged. No new skip marker was added. No local mutation check was run. Cljfmt and clj-kondo passed with no lint
warnings. Checks ran sequentially through `nice`; the sandbox denied its priority change but allowed the commands to
run.

Outside the sandbox, with real sockets and worker JVMs, the full suite passed: 947 tests, 4,272 assertions, no failures
or errors. Formatting, lint and the Markdown check passed too.

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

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

### Canceled CI follow-up, 2026-12-16

Added fast tests for the exact lock deadline, the setup flag on a machine wait failure and a direct one-millisecond
pause on an interrupted caller. All three fail on their corresponding hand changes. Added direct coverage of an empty
inherited reservation and resource fields in failure and combined reports. The lock behavior and existing resource
bounds stay unchanged. The only new skip is the coordinator's event-poll interval, whose exact size changes reply
latency. Source hashes are checked after each hand probe.

The changed namespaces ran 666 tests and 3,414 assertions. All reported failures are the sandbox's loopback denial in 23
socket tests. The new lock tests pass, and each rejects its reported survivor or uncovered body change. The full suite
ran once: 963 tests and 4,282 assertions, with the same socket-only failures. Cljfmt and clj-kondo passed.

Outside the sandbox the full suite passed: 963 tests, 4,361 assertions, no failures. Local mutation checks of the
changed lines, each against the file's own tests, killed every mutant: lock 36, main 65, transport 33, socket worker 33.

## Implementation notes, 2026-12-11

Part 1 implements canonical-folder exclusion before every command's checks, loading, cache access and editing paths.
`mutacio.lock` keeps one open channel per held file in a JVM registry. Locks live outside the project in the host's lock
folder, with property and environment overrides. An exclusive owner file and a shared liveness file keep the folder
taken until every process ends. Children receive the paths and a run token through a property read only by `-main`.
Reports record acquisition time as `:lock-ms` in whole milliseconds. Files stay on disk; locks release in `finally`, on
shutdown and when the operating system ends a process.

New isolated tests cover canonical aliases, separate folders, read-only projects, editing commands, same-JVM contention
without a second channel, exceptions, successive calls and cross-process contention. The parent-death test uses the
permitted simulation instead of SIGSTOP: a real child JVM holds shared liveness until a release signal. After forcibly
killing its parent, a second command fails; after the child ends, a command succeeds. This exercises the rule future
baseline workers must also use. Existing per-target and stuck-mutant child tests check the current child paths.

Part 1 shipped here. The 2026-12-16 notes above cover part 2; part 3 remains open. No `--jobs` option is added here.

Verification: `clojure -M:test` passed with 715 tests and 2,927 assertions.
`clojure -M:cljfmt check src test test-projects` passed.
`clojure -M:clj-kondo --cache false --lint src test test-projects` reported zero errors and zero warnings.
`npm exec --yes prettier@3.9.9 -- --check "**/*.md"` passed with Node v24.22.3 on PATH. The 29 lock tests also passed
with 72 assertions while an unrelated folder lock was held in the same JVM. The cache-folder failure regression passed
alone with four assertions. No local mutation check was run; CI runs it.
