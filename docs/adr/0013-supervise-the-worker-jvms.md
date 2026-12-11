# ADR 0013: Supervise The Worker JVMs

## Status

Proposed, 2026-12-04

2026-12-11: [ADR 0019](0019-record-the-baseline-in-parallel-worker-jvms.md) amends the baseline parts: deadlines,
readiness, setup failures, baseline state transitions and replacement baseline cost. A failed or missing baseline job
stops setup. Each try gets a new full test limit and a 10 s supervisor margin. A job can need two recordings and one
plain try. An interruptible explicit timeout can retry. A default-limit recording timeout or any stuck try stops setup
without retry, with exit code 2. Explicit timeouts stay serial in the first release. Worker setup is bounded by the
5-minute load deadline plus the try deadlines of the slowest worker's jobs. Dumps and shutdown each get at most 10 s.
Main retains its serial allocation through worker shutdown and serial test execution. Later mutant replacements receive
merged coverage, without another full baseline.

## Context

This record builds on the worker JVMs in [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md) and the messages and
generations in [ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md). A mutant, a plan or the load of a
namespace can hang. A worker can crash or run out of memory. The main JVM must finish the run and keep each outcome or
list the mutant as not reached. [ADR 0014](0014-keep-mutation-runs-apart.md) limits each run to its own workers.

## Decision

The main JVM supervises each worker with deadlines and observes both its connection and its process. It ends a failed
worker and replaces it under the rules below.

- **Two kinds of time limit.** The worker times the tests of each mutant, as `run/run-tests` does now, and sends a
  timeout as a normal result. The deadline of the main JVM is only a backstop for a worker that hangs, with a wider
  margin, so the two do not race under load. A missed deadline is a hung worker, not a timeout of a mutant.
- **Deadlines of a worker.** The main JVM gives each phase a deadline. The start of the JVM and the load of the
  namespaces get 5 minutes, since `--timeout` limits only tests, as `run/baseline` uses it now. The first run of all the
  tests starts at `:baseline-started`, and gets the limit of the baseline, 10 minutes, or `--timeout` when it is given.
  The check of a plan runs with the timeout of the run: `--timeout` when it is given, or else the default timeout from
  the first run of all the tests. The plan of a batch gets twice that timeout, plus 10 s, so a check that is slow but
  passes ends before the deadline. The deadline of a mutant is twice the timeout in the `:plan` message, plus time to
  load and restore it. When a worker misses a deadline, a thread apart from the loop of the main JVM writes the thread
  dump of the worker to the log (`jcmd PID Thread.print`), so the report shows where it hung. The dump has a time limit
  of its own, 10 s. Then the worker is ended, with a dump or without one, and the loop goes on with the other workers
  meanwhile.
- **The end of a worker.** The main JVM sees the end of a worker by two signals: the end of the connection, and
  `Process.onExit`. It records the exit code with the reason, such as 137 when the system ended the worker for its
  memory. A worker that loses its connection to the main JVM halts at once, and the main JVM ends all workers when it
  ends, from a shutdown hook.
- **Memory.** A worker watches the memory that stays after a garbage collection, not the memory in use at a moment: the
  young pools fill up and empty all the time. It sets a collection usage threshold of 90 % of the maximum on each heap
  pool that has one (`MemoryPoolMXBean/setCollectionUsageThreshold`), which in practice is the old pool. When a
  collection leaves a pool above it, the worker sends `:memory-error` for the mutant that runs, and ends.
  `-XX:+ExitOnOutOfMemoryError` covers a mutant that fills the memory before a collection shows it. That mutant gets the
  outcome `:memory-error` and does not go back on the queue, since it would fail in the same way again. Each `:done`
  message holds the used heap after the last collection, so a growth from batch to batch shows.
- **Stops.** A stuck mutant has an outcome: the worker is ended, and a new worker takes the rest of the batch. A plan
  that stays stuck makes the mutants of its definition not reached, as `run/run-all` lists them now, and they do not go
  back on the queue. A failed restore ends the worker, and keeps the outcome that the worker sent. A crash leaves the
  mutant that ran with no outcome: it goes back on the queue once, and after a second crash it gets the outcome
  `:crashed`. A stuck plan, a failed restore and a crash give exit code 2 at the end. A stuck mutant counts as caught,
  as [ADR 0016](0016-keep-a-run-going-after-a-stuck-mutant.md) sets for a run without workers, and its id goes in
  `:restarts`.
- **Limits of new workers.** A worker that fails before `:ready` stops the run at once, since a broken setup fails in
  the same way each time. After that, the main JVM starts no new worker after a set number of new workers in a row with
  no mutant done, as the restart intensity of an OTP supervisor does.
- **Output of a worker.** The main JVM keeps the last lines of the output of each worker, and prints them with the
  reason when the worker crashes, hangs or stops. A line from the connection that it cannot read as a message goes to
  the log as it came, and the worker counts as crashed.

Each worker also gets `-XX:+ExitOnOutOfMemoryError`, so a worker without memory ends and does not hang. The log path and
the thread dump fallback on other systems are in [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md).

### Failures

Each failure of a worker ends that worker only. The main JVM decides what happens to the mutant that ran, and starts a
new worker for the work that is left. The `:started` message tells the main JVM which mutant ran.

```mermaid
stateDiagram-v2
  [*] --> Starting
  Starting --> Ready: loaded, the tests pass
  Starting --> RunStops: fails before ready
  Ready --> Running: takes a batch
  Running --> Ready: batch done
  Ready --> Stopped: no work left
  Running --> Stuck: the tests of a mutant run past the timeout
  Running --> OutOfMemory: memory above 90 %, or exit on OutOfMemoryError
  Running --> Hung: no message before the deadline
  Running --> Crashed: the connection ends, or the process ends
  Stuck --> Replaced: the mutant is timed out
  OutOfMemory --> Replaced: the mutant is memory-error
  Hung --> Replaced: thread dump, end the process, the mutant goes back once
  Crashed --> Replaced: the mutant goes back once, then is crashed
  Replaced --> [*]: a new worker takes the rest of the batch
  RunStops --> [*]: exit code 2
  Stopped --> [*]
```

| Failure                                                        | How the main JVM sees it                                                    | The mutant that ran                                            | Then                                                                  |
| -------------------------------------------------------------- | --------------------------------------------------------------------------- | -------------------------------------------------------------- | --------------------------------------------------------------------- |
| The tests of a mutant run past the timeout, and a thread stays | `:result` with `:stuck` from the worker                                     | timed out                                                      | End the worker, start a new one.                                      |
| The worker runs out of memory                                  | `:memory-error` from the watchdog, or exit by `-XX:+ExitOnOutOfMemoryError` | `:memory-error`, not run again                                 | End the worker, start a new one.                                      |
| The system ends the worker for its memory                      | the connection ends, `Process.onExit` with exit code 137                    | goes back on the queue once, then `:crashed`                   | Start a new worker.                                                   |
| The worker hangs, for example in the load of a mutant          | no message before the deadline                                              | goes back on the queue once, then `:crashed`                   | Thread dump to the log within 10 s, end the process, start a new one. |
| The worker crashes                                             | the connection ends, `Process.onExit`                                       | goes back on the queue once, then `:crashed`                   | The last lines of its output go to the log. Start a new one.          |
| A plan stays stuck without a mutation                          | `:result` with `:plan-stuck`                                                | the mutants of the definition are not reached                  | End the worker, start a new one.                                      |
| A test changes a file in the folder                            | the file guard of the main JVM, after each result                           | the outcomes since the last clean check do not go to the cache | Stop all workers. Exit code 2.                                        |
| New workers fail again and again                               | K new workers in a row with no mutant done                                  | the work left does not run                                     | Stop all workers. Exit code 2.                                        |
| Another run uses this folder                                   | the lock of the project folder                                              | none ran                                                       | The command stops before it starts. Exit code 2.                      |

When the main JVM ends first, no worker stays behind:

```mermaid
sequenceDiagram
  participant U as User
  participant M as Main JVM
  participant W as Worker JVMs
  alt Ctrl-C or kill
    U->>M: SIGINT or SIGTERM
    M->>W: shutdown hook ends each worker (destroyForcibly)
    Note over M: the cache keeps the outcomes that came, the next run goes on from there
  else the main JVM is killed with kill -9, or crashes
    Note over M: no shutdown hook runs
    W->>W: the connection ends, or a write fails
    Note over W: the worker halts at once (Runtime.halt)
  end
```

A worker that halts restores nothing in the files: the runner never writes a mutant to a file, so the source stays as it
was. The cache holds only the outcomes that the main JVM recorded, so a stopped run goes on from there, as now.

## Options

### End and replace a failed worker (chosen)

- Good, because the other workers can finish work while the main JVM handles the failed one.
- Good, because deadlines bound hangs, and the retry rules stop repeated crashes from running forever.
- Bad, because the main JVM must track phases, outcomes, retries and the limit of new workers.
- Bad, because a replacement pays another JVM start, namespace load and baseline.

### Stop the whole run at the first failed worker (rejected)

- Good, because the main JVM needs no replacement or requeue rules.
- Bad, because one stuck mutant prevents the other workers from completing the remaining work.

## Consequences

- A stuck mutant, failed restore, stuck plan or crash gives exit code 2 at the end.
- A mutant with `:memory-error` does not run again. A crashed mutant runs again at most once, then gets `:crashed`.
- A setup failure before `:ready` stops the run at once. Repeated workers with no mutant done stop further replacements.
- Thread dumps and the last lines of worker output explain failures without blocking the loop of the main JVM.
- A worker that halts leaves the source files unchanged. Only outcomes recorded by the main JVM remain in the cache.
- Timeouts under load still need the second run in [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md), under the
  core lock rules in [ADR 0014](0014-keep-mutation-runs-apart.md).

## Confirmation

- Tests end a worker in the middle of a batch, crash it twice on the same mutant, and make a plan stay stuck. The run
  ends each time, with exit code 2, and every other mutant has an outcome or is listed as not reached.
- A test has slow namespace loading and fast tests. Loading uses its own deadline.
- A test gives `--timeout` much longer than the tests in the coverage record. The plan uses the timeout of the run.
- A worker that never sends its first plan reaches the plan deadline and ends.
- A thread dump has at most 10 s. The worker ends with or without a dump, while other workers continue.
- A memory peak that a collection frees sends no `:memory-error`. Memory that stays above the threshold does.
- A worker that fails before `:ready` stops the run. A failing first test run points to shared resources and the worker
  number or `--jobs 1`.
- K new workers in a row with no mutant done stop the run.

## Implementation

1. Deadlines, the replacement of a worker, the rules for a mutant that goes back on the queue, and the limit of new
   workers (MC-0063). Observe both the connection and `Process.onExit`, record the exit code, collect thread dumps, and
   add the memory watchdog. Test hangs, crashes, a stuck plan and memory freed by a collection.

## Revisit when

- A worker uses more memory with each batch, so it must be replaced after a set amount of work.
- A phase deadline ends a worker whose tests would finish within their timeout.
- Replacements reach the restart limit on a run whose remaining mutants can complete in a new worker.

## More Information

- The task: [MC-0063](../../backlog/tasks/mc-0063%20-%20Replace-a-worker-that-hangs-crashes-or-runs-out-of-memory.md).
- The code: `run-mutant`, `run-all` and `baseline` in [`src/mutacio/run.clj`](../../src/mutacio/run.clj), and the child
  process handling in [`src/mutacio/main.clj`](../../src/mutacio/main.clj).
- The memory watchdog and process comparison:
  [PIT](https://github.com/hcoles/pitest/tree/1c6bfcdfdc6078313f5377b31630331e3fb56a33) (`MutationTestMinion`,
  `MutationTestProcess`, `MemoryWatchdog`).
- The study in [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md) also covers Gradle v9.9.3, Bazel 9.3.3, Pekko
  1.7.1, OTP 29.1.3, Stryker-JS v10.1.1 and Surefire 3.6.1.
