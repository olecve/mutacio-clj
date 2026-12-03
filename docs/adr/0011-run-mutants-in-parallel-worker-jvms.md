# ADR 0011: Run Mutants In Parallel In Worker JVMs That The Main JVM Feeds

## Status

Proposed, 2026-12-03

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

- **A mutant cannot leave its JVM.** It holds rewrite-clj zippers (`:form-loc`, `:wrapper` in `run/run-mutant`). Test
  plans, coverage and `killed-by` hold Vars.
- **A test plan runs tests.** `run/test-plan` runs the selected tests of a definition without a mutation, to find a plan
  that gets stuck, to fall back to every test when the selection is not safe, and to set the timeout of the plan.
- **The baseline does three things.** It shows that the tests pass without a mutation, it records which tests call each
  definition, and it times the tests for the default timeout. It also leaves state in its JVM.
- **The file guard assumes one runner.** `guard/look` runs after each mutant, assumes that no test runs while it takes
  its snapshot, and blames the mutant that ran last.
- **Output on stdout is not only the runner's.** `run/run-tests` binds `*out*` only in the test thread. Logging, other
  threads, the JVM and child processes write to the standard output directly.

Two reviews of a first draft of this record found these facts. They agreed on the architecture and on the changes below.
A study of how other tools run work in worker processes added the rest: PIT, the mutation tester for Java, Gradle
workers, Bazel persistent workers, Pekko, Erlang/OTP supervisors, Stryker and Surefire. A study of remote deployment in
Akka and Pekko, and of remote spawn in Erlang, found that they send data, such as a class name and its arguments, and
never code: the code must be on the other node already. This record does the same, and adds the generation of a worker
from the way an `ActorRef` names one incarnation of an actor.

## Decision

With `--jobs N`, the main JVM coordinates N worker JVMs. Each worker starts once, loads the namespaces once, and takes
batches of work from the main JVM until no work is left. The main JVM gives the most costly batch first, so the workers
end at about the same time. The runner needs JDK 21 or later (MC-0059).

The design follows the actor model. Each worker is an actor: it has its own state, the loaded namespaces, and it only
receives and sends messages. The main JVM is one more actor, and it is the only one that changes the queue of work, the
cache, the reports and the progress. So no state is shared.

- **Default.** Without `--jobs`, the run stays in the main JVM, as now, so a REPL, a debugger and `JAVA_TOOL_OPTIONS`
  work as before. The worker loop runs through a transport, so a test can drive it in the main JVM with no process.
- **The main JVM.** It finds the targets and their mutants, as now. It keeps the batches, the assignments and the
  deadlines, writes the cache and the reports of each target, prints the progress, and gives the exit code.
- **The workers.** A worker is a child JVM with the classpath and the JVM options of `--jvm-per-target`. Each worker
  gets `-XX:MaxRAMPercentage` of about 75 / N and `-XX:ActiveProcessorCount` of the cores / N, so that N workers do not
  take all the memory and their garbage collectors and compilers do not take all the cores. A heap size of the command,
  such as `-Xmx`, `-XX:MaxHeapSize`, `-Xms` or `-XX:InitialHeapSize`, comes before `MaxRAMPercentage` in the JVM: the
  maximum heap is at least the initial heap. So when the command has one, each worker keeps it, since the tests can need
  it, and the run warns when N times the larger of them is more than 75 % of the memory. It also gets
  `-XX:+ExitOnOutOfMemoryError`, so a worker without memory ends and does not hang.
- **Worker number.** Each worker gets its number N, its slot, from 1, as the system property `mutacio.worker` and the
  environment variable `MUTACIO_WORKER`. The main JVM has no number. A test that needs a port, a database or a folder of
  its own can put the number in it, such as port `(+ 8080 (parse-long (System/getProperty "mutacio.worker" "0")))`, or
  take port 0. Workers on the same fixed port would make a test fail, and that failure would count as a kill and hide a
  gap.
- **Start of a worker.** After it connects, a worker gets an `:init` message: the targets, the test namespaces, the
  options of the run that change how tests run (`--timeout`, `-a`), and whether it records the coverage. It loads the
  targets and the tests, sends `:baseline-started`, and runs all the tests once without a mutation. Only then it asks
  for work. This first run keeps the fallback of `run/baseline`: when the tests fail only while the coverage is
  recorded, as with a test that compares a stored function with its Var, they run again without the record, and every
  mutant runs every test. The first worker then sends that the selection is off, and the other workers use it. When the
  tests also fail without the record, the run stops with exit code 2, and says that the tests probably share a port, a
  database or a file between the workers, and to use the worker number or `--jobs 1`. So each worker shows that the
  tests pass in its own JVM.
- **Shared coverage.** The first worker records which tests call each definition of every target, and the time of each
  test, and sends this to the main JVM (MC-0054). The record holds all that `run/test-plan` needs to choose the tests,
  such as `:recorded`, `:reached-outside` and `:hooked?`, not only the calls. The main JVM sends the record to each
  worker in a `:coverage` message before its first batch, and a worker takes no batch before it has the record. The
  other workers do not record coverage again. The keys hold the target and the definition.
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
- **Two kinds of time limit.** The worker times the tests of each mutant, as `run/run-tests` does now, and sends a
  timeout as a normal result. The deadline of the main JVM is only a backstop for a worker that hangs, with a wider
  margin, so the two do not race under load. A missed deadline is a hung worker, not a timeout of a mutant.
- **Timeouts.** An explicit `--timeout` keeps its meaning. The default timeout of a plan allows for the load of N
  workers. With `--jobs` greater than 1, a mutant that timed out runs again at the end, alone, before its outcome counts
  (MC-0058). So the load cannot turn a survivor into a timeout, and hide a gap. Until that second run, the timeout does
  not go to the cache, so a run that stops before it, such as on Ctrl-C, runs the mutant again next time.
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
- **Generations of a worker.** Each worker has a slot N, from 1, and a generation, from 1 in each slot. A new worker
  that takes the place of one that ended gets the next generation. The main JVM gives both in `:init`, and the worker
  puts them in each message. The main JVM drops a message whose generation is not the one that holds the slot now, such
  as a late `:result` of a worker that it ended for a deadline. So an outcome of an old worker never counts twice, and
  never counts after its mutant went back on the queue. An Akka `ActorRef` points at one incarnation of an actor in the
  same way.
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
  `:crashed`. Each of these stops gives exit code 2 at the end.
- **Limits of new workers.** A worker that fails before `:ready` stops the run at once, since a broken setup fails in
  the same way each time. After that, the main JVM starts no new worker after a set number of new workers in a row with
  no mutant done, as the restart intensity of an OTP supervisor does.
- **Output of a worker.** The main JVM keeps the last lines of the output of each worker, and prints them with the
  reason when the worker crashes, hangs or stops. A line from the connection that it cannot read as a message goes to
  the log as it came, and the worker counts as crashed.
- **File guard.** The main JVM takes the snapshot after all the workers started, and checks the folder after each
  `:result`, as `run/run-all` checks after each mutant now. The worker waits for a `:checked` message after each
  `:result`, and only then starts its next mutant, so its next mutant cannot undo a change before the check sees it. A
  file that changed stops the whole run, and the outcomes that the main JVM keeps apart do not go to the cache: those of
  all the batches that ran since the last clean check. With N workers, the main JVM cannot know which mutant changed the
  file, and a change and its undo by two workers between two checks can stay unseen. So the reference says that `--jobs`
  greater than 1 needs tests that do not write in the folder of the project, and that share no fixed port, database or
  folder between workers, with the worker number as the way to keep them apart. The main JVM writes the reports after
  all workers ended. A project whose tests use a port, a database or files outside their temporary folders must run with
  `--jobs 1`. The reference says this.
- **The command line.** `--jobs N` takes a whole number of 1 or more, or `auto` for half of the cores, at least 1, and
  no more than the core locks that are free (see "Isolation between runs"). It cannot go with `--jvm-per-target`,
  `--apply` or `--restore`. `-d`, `-s`, `--timeout`, `-a`, `--fresh` and `--iterate` work as without `--jobs`.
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

### Isolation between runs

Several runs can go on at the same time on one machine: from different sessions, terminals or agents, and from different
worktrees of the same project. A run never ends, uses or counts the workers of another run.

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
  parent: it gets the run id and token, and takes no lock of the folder, since its parent holds it for the whole run.
- **Core locks shared by all runs.** The runs of one user on one machine share the cores through lock files, one for
  each core the JVM sees (`availableProcessors`). Only workers take core locks. A run in one JVM, without `--jobs`,
  takes one core lock for itself. The main JVM of `--jobs` takes none, since it mostly waits for messages. Before it
  starts workers, a run takes at least one core lock in one step, so a run never holds a lock while it waits for
  another, and two runs cannot block each other. When no core lock is free, the run waits for one, up to a set time, and
  then starts one worker without a lock and says so, so a run never waits forever. `--jobs auto` takes the core locks
  that are free, at least one.
- **The lock folder.** It is `~/.cache/mutacio/locks/` followed by the host name, so runs on two machines with a shared
  home folder do not share core locks. The system property `mutacio.lock-dir` and the environment variable
  `MUTACIO_LOCK_DIR` set another folder, for example one that containers on one host share. The locks need a file system
  that supports `FileChannel/tryLock` between processes, such as a local disk. In one JVM, a single lock registry holds
  each lock file open once: `tryLock` throws `OverlappingFileLockException` for a lock that the same JVM holds, and
  closing a second channel to the same file can release a lock on some systems, so the registry counts a lock of its own
  JVM as taken without a second channel. The system releases the lock of a process that ends, also a crash.
- **The second run of a timeout.** A mutant that timed out runs again in a worker that holds the run's only core lock,
  after the run has released the core locks of its other workers. It waits until no other run holds a core lock, up to a
  set time. When that time passes, the outcome stays "timed out under load": it does not go to the cache, the report
  lists it apart, and the run gives exit code 2, so a timeout that load may have caused never counts as a confirmed one.
  Core locks do not see programs that are not mutacio runs, or JVMs that tests start, so the second run alone is the
  best that the run can do, and the report says this.

This is how a command gets its place on the machine, and how the second run of a timeout gets the cores to itself:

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
  K -- yes --> L["Release the core locks of the other workers"]
  L --> M{"Does another run hold a core lock?"}
  M -- no --> N["Run the mutant again in the one worker, and keep the new outcome"]
  M -- yes --> O{"Did the set time pass?"}
  O -- no --> M
  O -- yes --> P["Keep the outcome timed out under load: no cache, listed apart, exit code 2"]
  N --> Z
  P --> Z
```

### The protocol between the JVMs

Each worker has one TCP connection to the main JVM on the loopback address. The standard output and error of a worker
are only logs.

1. The main JVM opens a `ServerSocket` on `127.0.0.1`, on port 0, so the system gives a free port. It makes a random
   token for the run.
2. It starts each worker with `--worker`, and writes the port and the token to the standard input of the worker, so that
   the token does not show in the list of processes. The worker connects, and sends the token first. The main JVM closes
   a connection with a wrong token, or with no token after a time limit. A Unix domain socket in a folder that only the
   user can open, as PIT uses, is the other choice. It needs no token, but it does not work on old Windows.
3. Each side sends one EDN map on each line, in UTF-8, with `*print-length*`, `*print-level*` and
   `*print-namespace-maps*` bound, and flushes after each message. A message holds only keywords, symbols, strings,
   numbers and collections of them. It holds no Var, zipper or function.
4. The main JVM drains the standard output and error of each worker all the time into the log of the worker, as "Logs of
   the workers" says. A full pipe would stop the worker in the middle of a test.

The messages:

```clojure
;; worker -> main JVM
{:type :hello :token "…" :worker 2 :generation 1}           ; every message holds :worker and :generation
{:type :baseline-started}                                ; loaded, the first run of all the tests starts
{:type :ready}                                           ; the tests pass, it asks for work
{:type :coverage :defs {[app.core fmt] {:tests [app.core-test/formats] :recorded true}} :test-ms {app.core-test/formats 40}}
{:type :plan :batch 17 :plan {:kind :subset :tests [app.core-test/formats]} :timeout-ms 2060}
{:type :started :batch 17 :mutant "fmt/12:3/<->>"}         ; the deadline of the mutant starts
{:type :result :batch 17 :mutant "fmt/12:3/<->>" :outcome :killed :killed-by app.core-test/formats :ms 412}
{:type :done :batch 17 :heap-mb 410}

;; main JVM -> worker
{:type :init :worker 2 :generation 1 :targets [app.core] :tests [app.core-test] :options {:timeout nil :all-tests false} :record-coverage true}
{:type :coverage :defs {…} :test-ms {…}}                  ; the record of the first worker, before the first batch
{:type :batch :batch 17 :target app.core :source-hash "…" :mutants ["fmt/12:3/<->>" "fmt/12:9/inc->dec"]}
{:type :checked :mutant "fmt/12:3/<->>"}                   ; the file guard found no change, the next mutant can start
{:type :stop}
```

A worker makes the mutants of a batch again from the source of the target, with `forms/scope` and `cache/with-ids`. It
checks that the hash of the source is the hash that the main JVM read. It resolves the test symbols to its own Vars.

In the main JVM, one thread for each worker reads its lines, parses them, and puts `[worker message]` on one
`LinkedBlockingQueue`, the inbox. One loop takes from the inbox with `poll` and a time limit, up to the next deadline.
This loop owns all the state, so it needs no lock. It drops a message of a generation that no longer holds its slot. An
end of the connection, or a line that cannot be read, makes the worker crashed. The loop is a function of its state and
one message, so tests can give it messages with no process.

This is a normal run of one worker:

```mermaid
sequenceDiagram
  participant M as Main JVM
  participant W as Worker JVM
  M->>W: start with --worker, port and token on stdin
  W->>M: connect, :hello with the token
  M->>W: :init, the targets, the tests and the options
  Note over W: load the targets and the tests
  W->>M: :baseline-started
  Note over W: run all tests once
  W->>M: :ready
  M->>W: :coverage, the record of the first worker
  M->>W: :batch 17
  Note over W: make the plan, run the plan without a mutation
  W->>M: :plan, with its timeout
  loop each mutant of the batch
    W->>M: :started mutant
    Note over M: the deadline of the mutant starts
    Note over W: load the mutant, run the tests, restore
    W->>M: :result outcome
    Note over M: check the file guard
    M->>W: :checked
  end
  W->>M: :done, with the used heap
  M->>W: :batch 18, or :stop when no work is left
```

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

Measure it against batches after step 6 of the Implementation.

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

### The standard output of the worker for the protocol (rejected)

Rejected because tests, logging, other threads, the JVM and child processes write to the standard output, and a line of
theirs can break a message.

### prepl, nREPL or files for the protocol (rejected)

Rejected because each one has a problem here. prepl tags only the output of the `*out*` that it binds, so other output
breaks its messages, as on the standard output, and it opens an eval surface. nREPL adds a dependency. Files need
polling, and they stay behind after a crash.

## Consequences

- ADR 0010 keeps the command, the namespace skip, the reports of each target and the exit code. Its last step, child
  JVMs for the targets at the same time, is replaced by this record.
- MC-0054 becomes the record of coverage that the first worker sends. MC-0016 is `--jobs N`. MC-0058 is part of it.
- `--jvm-per-target` stays, for isolation of each target.
- A run with `--jobs N` uses about N times the memory of one JVM.
- Two commands for the same folder no longer both start, also `--apply` or `--restore` during a run: the second one
  stops. Runs in different worktrees, and their workers, share the cores but nothing else.
- The cache key holds the timeout policy, so an outcome of a run under load does not count for a later run without load
  unless the policy is the same.

## Confirmation

- A full run of this repository with `--jobs 4` and `--fresh` gives the same outcomes and the same `killed-by` as the
  run without `--jobs`. Each other timeout is checked and explained.
- `--jobs 1` with a worker gives the same outcomes as the run without `--jobs`.
- On the same commit and machine, with no other work, `--jobs 4` takes less than half of the time of the run without
  `--jobs`. The record gives the times of 1, 2 and 4 workers, and the memory of all the processes.
- Tests end a worker in the middle of a batch, crash it twice on the same mutant, and make a plan stay stuck. The run
  ends each time, with exit code 2, and every other mutant has an outcome or is listed as not reached.

## Implementation

The backlog milestone "Parallel worker JVMs" (`m-0`) holds these steps, one pull request each.

1. Plans, coverage and results with symbols, not Vars. `run/run-all` split into a function for each batch. Nothing
   changes for the user (MC-0060).
2. One record of coverage and of the time of each test for all targets, in one JVM. It saves a baseline for each target
   (MC-0054).
3. The worker loop and the loop of the main JVM, on a transport in one JVM, tested with no process (MC-0061).
4. One worker over a socket, behind a hidden option, with the same outcomes as the run without `--jobs` (MC-0062).
5. Deadlines, the replacement of a worker, the rules for a mutant that goes back on the queue, and the limit of new
   workers (MC-0063).
6. Timeouts under load, with a second run of a timed-out mutant (MC-0058), and N workers, the batches by cost, the
   progress for each definition, the file guard after each result, and the memory and core flags (MC-0016). These ship
   in the same release.
7. One run in a folder, which can ship before the other steps, and core locks shared by all runs (MC-0068).
8. Measure as the Confirmation says, and decide the default (MC-0064).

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
  [MC-0058](../../backlog/tasks/mc-0058%20-%20Fit-the-default-timeout-to-slow-tests.md),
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
- Remote deployment: Akka
  [2.6.20](https://github.com/akka/akka/blob/v2.6.20/akka-docs/src/main/paradox/remoting.md#creating-actors-remotely)
  and
  [2.10.2](https://github.com/akka/akka/blob/v2.10.2/akka-docs/src/main/paradox/remoting-artery.md#creating-actors-remotely),
  [Pekko 1.1.3](https://github.com/apache/pekko/blob/v1.1.3/docs/src/main/paradox/typed/from-classic.md#remote-deployment),
  the
  [addressing of actors](https://github.com/akka/akka/blob/v2.6.20/akka-docs/src/main/paradox/general/addressing.md),
  and the
  [fun encoding of Erlang/OTP 27.3](https://github.com/erlang/otp/blob/OTP-27.3/erts/doc/guides/erl_ext_dist.md#new_fun_ext).
