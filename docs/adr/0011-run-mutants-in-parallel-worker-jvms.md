# ADR 0011: Run Mutants In Parallel In Worker JVMs That The Main JVM Feeds

## Status

Proposed, 2026-12-03

2026-12-11: [ADR 0019](0019-record-the-baseline-in-parallel-worker-jvms.md) amends the baseline parts: retained test
state, first-worker coverage, main ownership, guard snapshots, work skipping, `--jobs`, delivery order and baseline
confirmation. Baseline jobs run first, then main merges one record. Explicit `--timeout` and `-a` keep the baseline
serial. Main holds its serial core share and shared machine access throughout the run. Baseline keys separate serial and
jobs modes without N. Outcome keys stay unchanged. Children receive `--jobs`. MC-0106 follows MC-0105 and its first
measurements, before mutant work. The mutant design below remains for later.

## Context

The runner runs one mutant at a time. One JVM cannot run two mutants at the same time: each mutant replaces a form in
the live namespace, so the tests of one mutant would see the other ([ADR 0001](0001-mutation-testing-in-one-jvm.md)). So
a run uses about one core. A full run of this repository takes about 30 min on a machine with 8 cores.

[ADR 0010](0010-run-several-targets-in-one-command.md) runs several targets in one command, in one JVM or with
`--jvm-per-target` in a child JVM for each target, one after the other. Its last step was `--jobs N`: child JVMs for the
targets at the same time (MC-0016).

The measurement in the Outcome of ADR 0010 gives these facts:

- **No slowdown was seen in one long JVM.** The mutants of `mutacio.report` took 331 s after four other targets, and 348
  s alone in a new JVM. The loaded classes grew from 41,895 to 74,690. This is one sample of five targets, so it does
  not show that memory stays bounded on larger projects.
- **One target takes most of the time.** `mutacio.report` took 331 s of 717 s. With one target for each child JVM, the
  other children wait for the largest one.
- **A new JVM costs a start and a baseline.** Each baseline of all the tests took 26 s to 44 s.
- **Timeouts depend on the load.** A new JVM had 3 timeouts in `print-report` that one long JVM killed.

The code today has these facts:

- **A test plan runs tests.** `run/test-plan` runs the selected tests of a definition without a mutation, to find a plan
  that gets stuck, to fall back to every test when the selection is not safe, and to set the timeout of the plan.
- **The baseline does three things.** It shows that the tests pass without a mutation, it records which tests call each
  definition, and it times the tests for the default timeout. It also leaves state in its JVM.
- **The file guard assumes one runner.** `guard/look` runs after each mutant, assumes that no test runs while it takes
  its snapshot, and blames the mutant that ran last.

Two reviews of a first draft of this record found these facts. They agreed on the architecture and on the changes below.
A study of how other tools run work in worker processes added the rest: PIT, the mutation tester for Java, Gradle
workers, Bazel persistent workers, Pekko, Erlang/OTP supervisors, Stryker and Surefire.

[ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md), [ADR 0013](0013-supervise-the-worker-jvms.md) and
[ADR 0014](0014-keep-mutation-runs-apart.md) hold the protocol, supervision and isolation between runs.

## Decision

With `--jobs N`, the main JVM coordinates N worker JVMs. Each worker starts once, loads the namespaces once, and takes
batches of work from the main JVM until no work is left. The main JVM gives the most costly batch first, so the workers
end at about the same time. The runner needs JDK 21 or later (MC-0059).

The design follows the actor model. Each worker is an actor: it has its own state, the loaded namespaces, and it only
receives and sends messages. The main JVM is one more actor, and it is the only one that changes the queue of work, the
cache, the reports and the progress. So no state is shared.

- **Default.** Without `--jobs`, the run stays in the main JVM, as now, so a REPL, a debugger and `JAVA_TOOL_OPTIONS`
  work as before.
- **The main JVM.** It finds the targets and their mutants, as now. It keeps the batches, the assignments and the
  deadlines, writes the cache and the reports of each target, prints the progress, and gives the exit code.
  [ADR 0013](0013-supervise-the-worker-jvms.md) sets the deadlines and worker replacement rules.
- **The workers.** A worker is a child JVM with the classpath and the JVM options of `--jvm-per-target`. Each worker
  gets `-XX:MaxRAMPercentage` of about 75 / N and `-XX:ActiveProcessorCount` of the cores / N, so that N workers do not
  take all the memory and their garbage collectors and compilers do not take all the cores. A heap size of the command,
  such as `-Xmx`, `-XX:MaxHeapSize`, `-Xms` or `-XX:InitialHeapSize`, comes before `MaxRAMPercentage` in the JVM: the
  maximum heap is at least the initial heap. So when the command has one, each worker keeps it, since the tests can need
  it, and the run warns when N times the larger of them is more than 75 % of the memory.
- **Shared coverage.** The first worker records which tests call each definition of every target, and the time of each
  test, and sends this to the main JVM (MC-0054, now done). The record holds all that `run/test-plan` needs to choose
  the tests, such as `:recorded`, `:reached-outside` and `:hooked?`, not only the calls. The main JVM sends the record
  to each worker in a `:coverage` message before its first batch, and a worker takes no batch before it has the record.
  The other workers do not record coverage again. The keys hold the target and the definition.
- **Batches.** A batch is the mutants of one definition, or a part of a large definition, with no more than a set number
  of mutants. Its cost is its number of mutants multiplied by the time of the tests that call the definition. The main
  JVM keeps the batches in cost order and gives the next one to a worker that asks. Each worker has one batch at a time.
  The cost only orders the work. It never changes an outcome.
- **Plans.** The worker makes the test plan of a batch, as `run/test-plan` does now, before the first mutant. It sends
  the plan and its timeout in a `:plan` message before the first mutant starts, so the main JVM can set the deadline of
  each mutant, and the cache and the reports show the plans that ran.
- **Results.** A worker sends each outcome when it has it. The main JVM shows it in the progress at once, but keeps it
  apart until a check of the file guard after it finds no change. Only then does the outcome go to the cache. It prints
  the line of a definition when its batch ends, so the lines of N workers do not mix.
- **Timeouts.** An explicit `--timeout` keeps its meaning. The default timeout of a plan allows for the load of N
  workers. With `--jobs` greater than 1, a mutant that timed out runs again at the end, alone, before its outcome counts
  (MC-0077). So the load cannot turn a survivor into a timeout, and hide a gap. Until that second run, the timeout does
  not go to the cache, so a run that stops before it, such as on Ctrl-C, runs the mutant again next time.
  [ADR 0014](0014-keep-mutation-runs-apart.md) sets the core lock rules for this second run.
- **File guard.** The main JVM takes the snapshot after all the workers started, and checks the folder after each
  `:result`, as `run/run-all` checks after each mutant now. The worker waits for a `:checked` message after each
  `:result`, and only then starts its next mutant, so its next mutant cannot undo a change before the check sees it. A
  file that changed stops the whole run, and the outcomes that the main JVM keeps apart do not go to the cache: those of
  all the batches that ran since the last clean check. With N workers, the main JVM cannot know which mutant changed the
  file, and a change and its undo by two workers between two checks can stay unseen. So the reference says that `--jobs`
  greater than 1 needs tests that do not write in the folder of the project, and that share no fixed port, database or
  folder between workers, with the worker number as the way to keep them apart. The main JVM writes the reports after
  all workers ended. A project whose tests use a port, a database or files outside their temporary folders must run with
  `--jobs 1`. The reference says this. [ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md) defines the
  `:result` and `:checked` exchange.
- **The command line.** `--jobs N` takes a whole number of 1 or more, or `auto` for half of the cores, at least 1, and
  no more than the core locks that are free (see [ADR 0014](0014-keep-mutation-runs-apart.md)). It cannot go with
  `--jvm-per-target`, `--apply` or `--restore`. `-d`, `-s`, `--timeout`, `-a`, `--fresh` and `--iterate` work as without
  `--jobs`.
- **Runs that skip work.** A target whose outcomes the cache holds all, with the same key, starts no worker and runs no
  baseline, as now. With `--iterate` after a change of the sources, the coverage is recorded again. The mutants that got
  stuck in an earlier run go to the end of the queue, as `cache/plan-run` orders them now.
- **Spec instrumentation.** Each worker records the instrument options of spec from before it loads the tests to its
  end, as `run/with-instrument-recording` does in the main JVM now, so a mutant that is restored keeps its
  instrumentation.
- **The order of the reports.** The outcomes come back in any order. The main JVM puts them in the order of the mutants
  in the source before it summarizes a target, and it summarizes a target only when each of its mutants has an outcome
  or is not reached. `report/summarize` reads the outcomes of a definition together: a mutant that no test reached
  counts as survived when a test killed another mutant of its definition.
- **Ctrl-C.** The run stops as it does now: the shutdown hook ends each worker, the cache keeps the outcomes that passed
  a check of the file guard, no report is written, and the next run goes on from the cache. The outcomes that the main
  JVM keeps apart are lost, and the next run runs them again.
- **Logs of the workers.** The main JVM writes all the output of a worker to `.mutate-cache/workers/N.log`, and prints
  only the last lines of it with the reason when the worker fails. The cache folder is outside the file guard.
- **Other systems.** `jcmd` comes with a JDK but not with a JRE. When it is not in `java.home`, the main JVM sends
  `SIGQUIT` to the worker on Linux and macOS, so the worker writes its thread dump to its log, and on Windows it writes
  no dump. On Windows, `destroyForcibly` ends a worker, and its exit code is 1, not 137, so the reason of a crash says
  less.

Workers start and exchange plain data as [ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md) defines,
including `:init`, `:coverage`, `:plan` and `:checked`. [ADR 0013](0013-supervise-the-worker-jvms.md) sets their phase
deadlines, memory checks and replacement rules. [ADR 0014](0014-keep-mutation-runs-apart.md) sets the run locks and the
conditions for the second run of a timed-out mutant.

## Options

### Threads in one JVM (rejected)

Rejected because two mutants that are loaded at the same time change the outcome of the tests of each other.

### A child JVM for each target, at the same time (rejected)

This was the last step of ADR 0010.

- Good, because `--jvm-per-target` already starts and reads the children.
- Bad, because the largest target sets the time of the run: `mutacio.report` took 331 s of 717 s.
- Bad, because each child runs its own baseline.

### A new child JVM for each batch (rejected)

PIT does this: it starts a new JVM for the mutants of each class.

- Good, because the main JVM needs no protocol: a batch is a command line with `-d`.
- Good, because each batch starts in a clean JVM.
- Bad, because each batch pays a JVM start and the loading of the namespaces. PIT changes one class of a running JVM
  cheaply. The runner loads Clojure namespaces, and a baseline takes 26 s to 44 s.

### Long-lived workers that take batches from the main JVM (chosen)

- Good, because a worker starts and loads once, and one record of coverage serves all workers.
- Good, because a worker that ends its batch early takes the next one, so the load stays balanced.
- Bad, because the main JVM and the workers need a protocol, and a worker that crashes or hangs must be found and
  replaced.
- Bad, because the outcomes of one target come from several workers.
- Bad, because each worker runs in a different order than one JVM, so a test that leaves state behind can give another
  outcome. ADR 0010 found no such test in this repository.

### One mutant for each request (deferred)

- Good, because it gives the best balance, and a crash loses one mutant.
- Bad, because each mutant needs a round trip, and a worker makes the plan of a definition again when its mutants go to
  different workers.

Measure it against batches after the timeouts and N workers ship together (MC-0077 and MC-0016).

### Threads and queues of the JDK for the actors (chosen)

- Good, because the runner gets no new dependency. The dependencies of the runner go on the classpath of the project
  that it tests, next to the code under test.
- Good, because a plain thread can block on the input of a socket, and `poll` with a time limit lets the loop end a
  worker at its deadline.
- Bad, because the loops are code of the runner, not of a library.

### core.async for the actors (rejected)

- Good, because channels show the events and the end of a worker clearly, and `alts!!` with `timeout` shows "an event or
  a deadline".
- Bad, because it adds `tools.analyzer.jvm` and ASM to the classpath of the project under test, where they can clash
  with the versions of the project.
- Bad, because a socket blocks, so each worker still needs a thread to read it. Then the channels give little more than
  the queues of the JDK.

### Manifold, Missionary or Promesa for the actors (rejected)

Rejected because each one adds a dependency to the classpath of the project under test, and none removes the work of the
process: framing, the end of a process, retries and deadlines. Missionary has the best model of cancel and clean up, but
it is a large change of style for a pool of N processes.

### Clojure agents for the actors (rejected)

Rejected because an action that blocks cannot be stopped by a later action, and agents have no time limits, so the
deadlines need another path anyway.

### Virtual threads for the readers (rejected for now)

Rejected because there are only N readers, so platform threads cost nothing that matters. JDK 21 allows them later.

## Consequences

- ADR 0010 keeps the command, the namespace skip, the reports of each target and the exit code. Its last step, child
  JVMs for the targets at the same time, is replaced by this record.
- MC-0054, now done, provides the record of coverage that the first worker sends. MC-0016 is `--jobs N`. MC-0077 is part
  of it.
- `--jvm-per-target` stays, for isolation of each target.
- A run with `--jobs N` uses about N times the memory of one JVM.
- The cache key holds the timeout policy, so an outcome of a run under load does not count for a later run without load
  unless the policy is the same.

## Confirmation

- A full run of this repository with `--jobs 4` and `--fresh` gives the same outcomes and the same `killed-by` as the
  run without `--jobs`. Each other timeout is checked and explained.
- `--jobs 1` with a worker gives the same outcomes as the run without `--jobs`.
- On the same commit and machine, with no other work, `--jobs 4` takes less than half of the time of the run without
  `--jobs`. The record gives the times of 1, 2 and 4 workers, and the memory of all the processes.
- The failure checks in [ADR 0013](0013-supervise-the-worker-jvms.md) pass.

## Implementation

The backlog milestone "Parallel worker JVMs" (`m-0`) holds these steps, one pull request each.

1. Plans, coverage and results with symbols, not Vars. `run/run-all` split into a function for each batch. Nothing
   changes for the user (MC-0060).
2. One record of coverage and of the time of each test for all targets, in one JVM. It saves a baseline for each target
   (MC-0054, now done).
3. Timeouts under load, with a second run of a timed-out mutant (MC-0077), and N workers, the batches by cost, the
   progress for each definition, the file guard after each result, and the memory and core flags (MC-0016). These ship
   in the same release.
4. Measure as the Confirmation says, and decide the default (MC-0064).

The worker loops (MC-0061) and one worker over a socket (MC-0062) are in
[ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md). Deadlines and worker replacement (MC-0063) are in
[ADR 0013](0013-supervise-the-worker-jvms.md). The folder lock, which can ship before the other steps, and shared core
locks (MC-0068) are in [ADR 0014](0014-keep-mutation-runs-apart.md).

## Revisit when

- `--jobs 4` is not faster than half of the run without `--jobs`, on a machine with 4 cores or more.
- The outcomes of `--jobs N` and the run without `--jobs` differ for a reason other than a timeout that the second run
  explains.
- A worker uses more memory with each batch, so it must be replaced after a set amount of work.
- The cost of a batch is wrong by more than a factor of 2 for most batches. Then take the cost from the times of the
  last run in the cache.

## More Information

- The measurement: the Outcome of [ADR 0010](0010-run-several-targets-in-one-command.md), on commit
  [`6ccafe0`](https://github.com/olecve/mutacio-clj/commit/6ccafe0000558fe7dc2df7c5e5f65f6507418a36).
- The tasks of the milestone "Parallel worker JVMs":
  [MC-0060](../../backlog/tasks/mc-0060%20-%20Keep-plans-coverage-and-results-as-plain-data.md),
  [MC-0061](../../backlog/tasks/mc-0061%20-%20Run-the-worker-loop-on-a-transport-in-one-JVM.md),
  [MC-0062](../../backlog/tasks/mc-0062%20-%20Run-one-worker-JVM-over-a-socket.md),
  [MC-0063](../../backlog/tasks/mc-0063%20-%20Replace-a-worker-that-hangs-crashes-or-runs-out-of-memory.md),
  [MC-0064](../../backlog/tasks/mc-0064%20-%20Measure-jobs-and-choose-the-default.md),
  [MC-0016](../../backlog/tasks/mc-0016%20-%20Run-mutants-in-parallel.md),
  [MC-0054](../../backlog/tasks/mc-0054%20-%20Share-one-baseline-across-targets.md),
  [MC-0058](../../backlog/tasks/mc-0058%20-%20Fit-the-default-timeout-to-slow-tests.md) (done: the default timeout and
  the second run),
  [MC-0077](../../backlog/tasks/mc-0077%20-%20Run-a-timed-out-mutant-again-alone-under-the-load-of-other-runs.md),
  [MC-0059](../../backlog/tasks/mc-0059%20-%20Require-JDK-21-and-drop-the-JDK-17-workaround.md).
- The code that the design changes: `run-all`, `run-mutant`, `test-plan`, `coverage` and `baseline` in
  [`src/mutacio/run.clj`](../../src/mutacio/run.clj); `mutate`, `mutate-source`, `this-jvm` and `copy-output` in
  [`src/mutacio/main.clj`](../../src/mutacio/main.clj); `look` in
  [`src/mutacio/guard.clj`](../../src/mutacio/guard.clj).
- core.async 1.9.865: `io-thread` uses virtual threads when the JVM has them (ASYNC-272), and it depends on
  `tools.analyzer.jvm`.
- The study of other tools: [PIT](https://github.com/hcoles/pitest/tree/1c6bfcdfdc6078313f5377b31630331e3fb56a33)
  (`MutationTestMinion`, `MutationTestProcess`, `MemoryWatchdog`), Gradle v9.9.3 (`ConnectionHandshake`, worker
  processes), Bazel 9.3.3 (persistent workers), Pekko 1.7.1 (work pulling, supervision), OTP 29.1.3 (supervisor restart
  intensity), Stryker-JS v10.1.1 (retry of a crashed runner) and Surefire 3.6.1 (`ForkedBooter`).
- The protocol: [ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md). Worker supervision:
  [ADR 0013](0013-supervise-the-worker-jvms.md). Run isolation: [ADR 0014](0014-keep-mutation-runs-apart.md).
