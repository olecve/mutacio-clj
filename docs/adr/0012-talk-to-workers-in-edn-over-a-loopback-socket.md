# ADR 0012: Talk Between The Main JVM And Its Workers In EDN Over A Loopback Socket

## Status

Proposed, 2026-12-04

2026-12-11: [ADR 0019](0019-record-the-baseline-in-parallel-worker-jvms.md) amends the baseline parts: startup,
`:record-coverage`, the full test run in each worker, first-worker `:coverage`, and the startup message sequence.
Workers load the whole inventory, then run assigned baseline jobs. Main merges the records before any mutant work.
Explicit `--timeout` and `-a` use the serial baseline and start no baseline worker. Each permitted try has a new limit
and a separate supervisor margin. Messages cannot extend a current deadline. Replacement JVMs and `--jvm-per-target`
children receive `--jobs` and retain ADR 0019's mode and fresh-command rules.

2026-12-14: The baseline probe uses the separate hidden main namespace `mutacio.socket-worker` instead of a `--worker`
command mode. The programmatic `:mutacio.main/socket-baseline` option starts one worker; the user-facing `--jobs` option
remains in MC-0105. ADR 0019's loading and assigned-job sequence applies.

## Context

This record builds on the main JVM and long-lived worker JVMs in
[ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md). The workers need a protocol that test output cannot break.
[ADR 0014](0014-keep-mutation-runs-apart.md) defines which run owns a worker and its run id and token.

The worker proposal started with these facts:

- **A mutant cannot leave its JVM.** It holds rewrite-clj zippers (`:form-loc`, `:wrapper` in `run/run-mutant`). Test
  plans, coverage and `killed-by` hold Vars.
- **Output on stdout is not only the runner's.** `run/run-tests` binds `*out*` only in the test thread. Logging, other
  threads, the JVM and child processes write to the standard output directly.

A study of remote deployment in Akka and Pekko, and of remote spawn in Erlang, found that they send data, such as a
class name and its arguments, and never code: the code must be on the other node already. This record does the same, and
adds the generation of a worker from the way an `ActorRef` names one incarnation of an actor.

## Decision

The main JVM and each worker exchange one EDN map per line over a loopback socket. Messages carry plain data and
identify the worker slot and generation.

- **Worker number.** Each worker gets its number N, its slot, from 1, as the system property `mutacio.worker` and the
  environment variable `MUTACIO_WORKER`. The main JVM has no number. A test that needs a port, a database or a folder of
  its own can put the number in it, such as port `(+ 8080 (parse-long (System/getProperty "mutacio.worker" "0")))`, or
  take port 0. Workers on the same fixed port would make a test fail, and that failure would count as a kill and hide a
  gap.
- **Generations of a worker.** Each worker has a slot N, from 1, and a generation, from 1 in each slot. A new worker
  that takes the place of one that ended gets the next generation. The main JVM gives both in `:init`, and the worker
  puts them in each message. The main JVM drops a message whose generation is not the one that holds the slot now, such
  as a late `:result` of a worker that it ended for a deadline. So an outcome of an old worker never counts twice, and
  never counts after its mutant went back on the queue. An Akka `ActorRef` points at one incarnation of an actor in the
  same way.
- **Start of a worker.** After it connects, a worker gets an `:init` message: the targets, the test namespaces, the
  options of the run that change how tests run (`--timeout`, `-a`), and whether it records the coverage. It loads the
  targets and the tests, sends `:baseline-started`, and runs all the tests once without a mutation. Only then it asks
  for work. This first run keeps the fallback of `run/baseline`: when the tests fail only while the coverage is
  recorded, as with a test that compares a stored function with its Var, they run again without the record, and every
  mutant runs every test. The first worker then sends that the selection is off, and the other workers use it. When the
  tests also fail without the record, the run stops with exit code 2, and says that the tests probably share a port, a
  database or a file between the workers, and to use the worker number or `--jobs 1`. So each worker shows that the
  tests pass in its own JVM.

The worker loop runs through a transport, so a test can drive it in the main JVM with no process.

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
4. The main JVM drains the standard output and error of each worker all the time into the log of the worker, as
   [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md) defines in "Logs of the workers". A full pipe would stop the
   worker in the middle of a test.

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

Every message also holds the run id and token, as [ADR 0014](0014-keep-mutation-runs-apart.md) requires. The examples
above show the message payloads. The shared identity fields apply to each message in both directions.

## Options

### EDN lines over a loopback socket (chosen)

- Good, because test output cannot enter the connection that carries messages.
- Good, because plain data lets a worker resolve its own Vars and make its own mutants from source.
- Bad, because the runner must frame and parse messages, check the token and drain the log pipes.

### A Unix domain socket (deferred)

- Good, because a folder that only the user can open needs no token, as PIT uses.
- Bad, because it does not work on old Windows.

### The standard output of the worker for the protocol (rejected)

Rejected because tests, logging, other threads, the JVM and child processes write to the standard output, and a line of
theirs can break a message.

### prepl, nREPL or files for the protocol (rejected)

Rejected because each one has a problem here. prepl tags only the output of the `*out*` that it binds, so other output
breaks its messages, as on the standard output, and it opens an eval surface. nREPL adds a dependency. Files need
polling, and they stay behind after a crash.

### Send code to a worker (rejected)

Rejected because the code must already be on the worker, as in Akka, Pekko and Erlang. The worker receives symbols, ids
and other data, then resolves them against its loaded code.

## Consequences

- The standard output and error remain logs. They cannot break an EDN message.
- A message holds no Var, zipper or function. A worker resolves test symbols and checks the source hash itself.
- One inbox and one loop own the state of the main JVM. Tests can drive the loop with no process.
- A late message from an old generation cannot count an outcome twice or count it after requeue.
- [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md) defines when coverage, plans and outcomes count.
  [ADR 0013](0013-supervise-the-worker-jvms.md) defines the deadlines and failures of this protocol.

## Confirmation

- The worker loop and the loop of the main JVM run through two queues in one JVM, with the same outcomes as now.
- One worker over a socket gives the same outcomes as the run without `--jobs`.
- Tests give the loop a late `:result` from a replaced generation. It drops the message.
- A test changes a file in one mutant and undoes it in the next, with messages handled late. The run stops.
- No worker starts a batch before `:coverage`, or the next mutant before `:checked`.
- Tests cover the fallback of `run/baseline` when coverage recording fails and the stop when tests fail without
  recording.

## Implementation

MC-0060 supplies plans, coverage and results with symbols, not Vars, and a function for each batch.

1. The worker loop and the loop of the main JVM, on a transport in one JVM, tested with no process (MC-0061). Behind a
   hidden option, a run goes through both loops in one JVM, with the same outcomes as now.
2. One worker over a socket, behind a hidden option, with the same outcomes as the run without `--jobs` (MC-0062). Pass
   `:init`, record coverage in the first worker, and drain standard output and error to the worker log.

## Revisit when

- Test output enters the protocol connection or prevents a message from being read.
- A message needs a value other than plain data, or a worker cannot make a mutant from its source and id.
- Loopback sockets with tokens no longer meet the supported systems or access rules. Then compare Unix domain sockets
  again.

## More Information

- The tasks: [MC-0061](../../backlog/tasks/mc-0061%20-%20Run-the-worker-loop-on-a-transport-in-one-JVM.md),
  [MC-0062](../../backlog/tasks/mc-0062%20-%20Run-one-worker-JVM-over-a-socket.md), and the plain data prerequisite,
  [MC-0060](../../backlog/tasks/mc-0060%20-%20Keep-plans-coverage-and-results-as-plain-data.md).
- The code: `run-all`, `run-mutant`, `test-plan`, `coverage` and `baseline` in
  [`src/mutacio/run.clj`](../../src/mutacio/run.clj); `forms/scope` in
  [`src/mutacio/forms.clj`](../../src/mutacio/forms.clj); `cache/with-ids` in
  [`src/mutacio/cache.clj`](../../src/mutacio/cache.clj).
- The socket comparison: [PIT](https://github.com/hcoles/pitest/tree/1c6bfcdfdc6078313f5377b31630331e3fb56a33).
- Remote deployment: Akka
  [2.6.20](https://github.com/akka/akka/blob/v2.6.20/akka-docs/src/main/paradox/remoting.md#creating-actors-remotely)
  and
  [2.10.2](https://github.com/akka/akka/blob/v2.10.2/akka-docs/src/main/paradox/remoting-artery.md#creating-actors-remotely),
  [Pekko 1.1.3](https://github.com/apache/pekko/blob/v1.1.3/docs/src/main/paradox/typed/from-classic.md#remote-deployment),
  the
  [addressing of actors](https://github.com/akka/akka/blob/v2.6.20/akka-docs/src/main/paradox/general/addressing.md),
  and the
  [fun encoding of Erlang/OTP 27.3](https://github.com/erlang/otp/blob/OTP-27.3/erts/doc/guides/erl_ext_dist.md#new_fun_ext).
