---
id: MC-0062
title: "Run one worker JVM over a socket"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0061"]
created_date: "2026-12-03"
updated_date: "2026-12-16"
references: ["https://github.com/olecve/mutacio-clj/pull/58"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

MC-0061 needs a real worker process. Its first round trip must carry a baseline job and record, without rerunning the
whole suite in every worker or mixing test output with the protocol.

### Fix

Use ADR 0012's loopback transport with the baseline lifecycle in
[ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md). Deliver baseline messages first. Mutant
batch messages follow for MC-0016.

- Open a `ServerSocket` on `127.0.0.1`, port 0. Start the hidden `--worker` entry. Send the port, run id and random
  token on stdin. Authenticate with bounded bootstrap waits. Assign worker slot and generation. Give the worker
  `mutacio.worker` and `MUTACIO_WORKER`.
- Send plain EDN maps, one per UTF-8 line. Validate shape and identities, bind printing limits and flush each message. A
  reader thread feeds the coordinator inbox. Keep output pipes drained to `.mutate-cache/workers/N.log`, with a bounded
  tail.
- Init carries all baseline targets and test namespaces in original order and result-affecting options. Load targets,
  then tests, under instrument recording. Send loaded, then wait for a job after the main snapshot barrier.
- Send baseline assignments, started/completed phase events, accepted record or setup failure, and job/worker stage
  times. Run only assigned work, with MC-0104 retries and plain fallback. Keep merge and publication in main.
- Project record data explicitly. Send no threads, Var snapshots, spec functions, zippers or guard atoms. Include input
  fingerprints, job identities and notes. A raw timed-out test result is not an EDN payload.
- Halt on parent connection loss. Main ends only its own `Process` objects, with bounded cleanup and a shutdown hook.
  Coordinate folder liveness with MC-0068 before a real worker can run.
- Time startup, load, messages, parse work and shutdown. Main owns user reports, caches and progress.

Later, carry mutant batches, source hashes and ids, merged coverage, staged plan events, results and `:checked`. A
replacement loads the original inventory and receives merged coverage. It does not record another full baseline. Worker
identifiers may name private resources. They must not change assertions or production branches. Use run identity as well
as worker identity for resources shared by different worktrees.

### Acceptance checks

- [ ] One real worker behind a hidden option runs an explicit baseline job and returns an EDN record with serial calls
      and conservative flags.
- [ ] Retry and plain fallback keep their job boundary. Baseline reuse starts no worker and no warmup suite.
- [ ] Full ordered loading preserves registrations and spec instrumentation. Stdout, stderr and child output cannot
      break messages.
- [ ] Bad tokens, malformed messages, wrong input identities, old generations and duplicate job replies do not publish
      work.
- [ ] Connection loss, Ctrl-C and child exit end only owned processes and leave no partial baseline record.
- [ ] Record Java startup/load, scan, wrap/tests/fixtures/unwrap, message bytes/parse time and merge costs.
- [ ] Later mutant messages preserve staged plan changes, source validation, guard acknowledgments and ordered results.

### Changes 2026-12-11

Changed the first socket milestone to baseline jobs. It uses the baseline portion of MC-0061. The folder and
child-liveness portion of MC-0068 gates real-worker delivery, not completion of its later timeout-retry work. MC-0105
uses this transport for N baseline workers. Mutant batches remain a later part of this task.

<!-- SECTION:DESCRIPTION:END -->

## Baseline implementation, 2026-12-14

The baseline path is built behind the programmatic `:mutacio.main/socket-baseline` option. `main/socket-baseline` also
provides a direct test entry. It starts one JVM through `mutacio.socket-worker`, with the parent's classpath, filtered
JVM options and folder lock identity. Stdin carries the ephemeral loopback port, run identity and random token. Every
socket message carries the run id and token. Workers load the complete ordered inventory, then use the existing baseline
job, retry, fallback, merge and publication loops. Exact reuse starts no process. Explicit timeouts and all-tests mode
keep the serial path. No `--jobs` command option is added.

The socket uses one plain UTF-8 EDN map per flushed line, with fixed print settings, an inbox reader and bounded reads
and writes. A malformed line becomes a setup error. Worker output is drained separately into `workers/<slot>.log` under
the cache directory, with a bounded diagnostic tail. Startup and loading share one deadline from launch. Failure cleanup
collects a bounded thread dump and ends only the owned Process. A shutdown hook handles coordinator shutdown; a lost
parent connection halts the worker even during test code. Main checks the final guard after process cleanup and writes
no partial baseline.

Tests cover the real-worker/serial baseline comparison on baseline-jobs, ordered loading and spec instrumentation, retry
and fallback boundaries, exact reuse, output isolation, bad tokens, malformed lines, wrong fingerprints, stale and
duplicate replies, connection loss, coordinator death, a hung worker, a stuck shutdown after the stop reply, process
ownership and failed publication. Transport tests cover UTF-8 round trips, fixed print settings, flushes, strict EDN,
receive timeouts including zero, and a blocked write. Tests use 8 s for real startup/load, 3 s for jobs and idle
commands, 1 s for shutdown and 200 ms for thread dumps. The hang test uses 6 s for startup/load; the nested-coordinator
tests allow 10 s for both JVMs to start and 2 s for exit. Queue authentication tests and socket receives use at most 1
s.

Verification in this session:

- `clojure -M:test` ran 818 tests with 3259 assertions. Its 7 failures and 16 errors came from the sandbox rejecting
  loopback binds with `Operation not permitted`, including the assertions that expected a later worker failure. The
  other test namespaces passed. Real worker startup and lifecycle checks remain unverified here and must pass in an
  environment that permits loopback sockets.
- Worker and CI timing tests passed: 21 tests, 67 assertions. Selected authentication, process ownership, bounded-write
  and message-time validation tests passed. The startup-deadline regression passed alone. Socket framing, parsing,
  flushing and zero-timeout behavior also passed over private streams without a network bind.
- Additional checks drove the existing coordinator and worker loops through the EDN stream transport. The six-test
  baseline matched serial coverage. Retry and plain fallback each completed two assignments, with the unrelated job
  running once.
- `clojure -M:cljfmt check src test test-projects` passed.
  `clojure -M:clj-kondo --cache false --lint src test test-projects` passed with zero warnings. Prettier 3.9.9 passed
  the check of every Markdown file using the cached package.

No local mutation check or Codex review ran. No commit, push or branch switch was made.

Main wall phases include process launch, connect, authentication, load, dispatch, merge and shutdown. Worker load and
message write/parse work and byte counts are separate report data, with separate CI timing rows. Current times stay out
of the cache. Mutant batches, worker replacement, multiple workers, core locks and warm workers remain open.

## Review fixes, 2026-12-15

Both findings were verified against the implementation.

- The output copier used a character reader. A pipe with only the start of a UTF-8 character made its read block after
  `ready()` returned true. Resetting the output flag did not wake it, and `join(0)` waited forever. The copier now polls
  available raw bytes, writes those bytes to the log and decodes its bounded diagnostic tail separately. Cleanup allows
  a bounded drain wait, signals and interrupts the copier, then waits at most 1000 ms for its streams to close. A zero
  stop wait skips the first join. This cleanup also runs if ending the process throws.
- The socket reader used unlimited `readLine()` before checking credentials. It now limits the hello to 4096 UTF-8 bytes
  before its newline and checks its token and identity before reading another frame. Invalid connections close; the
  coordinator accepts again within the same startup deadline. Each connection gets at most 1000 ms to authenticate.
  Ordinary messages have a finite 64 MiB line limit. An excess byte is a protocol error even without a newline.

Regression tests in `mutacio.socket-worker-io-test` use pipes and fake processes. They cover incomplete UTF-8 with the
peer still open, closure of the output log, a zero stop wait, split UTF-8 across polls, the diagnostic tail bound,
rejected connections followed by a valid worker over private streams, and an expired startup deadline. The original
copier failed the incomplete-UTF-8 test: its thread and log remained open.

`mutacio.transport-frame-test` uses in-memory streams and fake sockets. It covers refusal after one excess byte without
reading the whole input, UTF-8 byte counting, exact limits, EOF, token validation before the next frame, connection
closure, ordinary message limits and the larger limit after authentication. The real-socket test
`rejected-bootstrap-connections-do-not-prevent-a-correct-worker-from-connecting` in `mutacio.socket-worker-test` sends a
wrong token and an oversized hello without a newline, checks both connections close, then authenticates the correct
worker and exchanges a message. It must run outside this sandbox, along with the existing real-socket and worker JVM
tests. These tests were not weakened for the sandbox.

Verification for these review fixes:

- The final focused run of `mutacio.socket-worker-io-test` and `mutacio.transport-frame-test` passed: 11 tests, 42
  assertions. The transport test also checks that the socket reader consumes only 4097 bytes of an oversized hello, with
  no read ahead before authentication.
- Selected socket-free tests in `mutacio.socket-worker-test` and `mutacio.transport-test` passed: 23 tests, 138
  assertions. These include queue authentication, owned-process termination, framing over private streams and bounded
  writes.
- `clojure -M:test -r 'mutacio\.(?!(?:socket-worker|transport)-test$).*-test$'` ran 785 tests with 3112 assertions. It
  ran `mutacio.apply-test`, `mutacio.cache-test`, `mutacio.forms-test`, `mutacio.git-test`, `mutacio.guard-test`,
  `mutacio.html-test`, `mutacio.lock-test`, `mutacio.main-test`, `mutacio.mutation-summary-test`, `mutacio.parser-test`,
  `mutacio.progress-test`, `mutacio.report-test`, `mutacio.run-test`, `mutacio.socket-worker-io-test`,
  `mutacio.temp-dir-test`, `mutacio.transport-frame-test` and `mutacio.worker-test`. Five assertions in
  `narrow-run-does-not-mark-gaps-as-new-after-full-run` failed because this session edited `transport.clj` during its
  file guard. With edits stopped, that test passed on an isolated rerun: 10 assertions. There were no other failures and
  no errors.
- Cljfmt passed for `src test test-projects`. Uncached clj-kondo passed on the same paths with zero errors and zero
  warnings. Prettier 3.9.9 passed for every Markdown file, with Node v24.22.3 on `PATH`.
- The CLI requested uncached Clojure 1.12.8. Its dependency download failed in the sandbox, and the approval request
  failed. All successful Clojure commands above used the cached version through
  `-Sdeps '{:deps {org.clojure/clojure {:mvn/version "1.12.7"}}}'`. Project dependency files were not changed.

No local mutation check, Codex review, commit, push or branch switch ran. To finish validation outside the sandbox, run
`clojure -M:test -n mutacio.socket-worker-test -n mutacio.transport-test`. This includes the new real-socket reconnect
test and all existing socket and worker lifecycle tests.

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

### Problem

The worker loop of MC-0061 runs in one JVM. It must run in a child JVM, with a protocol that the output of tests cannot
break ([ADR 0012](../../docs/adr/0012-talk-to-workers-in-edn-over-a-loopback-socket.md), "The protocol between the
JVMs").

### Fix

- The main JVM opens a `ServerSocket` on `127.0.0.1`, port 0, and starts one worker with `--worker`. It writes the port
  and a random token to the standard input of the worker, and sends `:init` with the targets, the tests and the options
  after the worker connects. The worker gets `-Dmutacio.worker=N` and `MUTACIO_WORKER=N`.
- One EDN map on each line, in UTF-8, with only plain data. One reader thread puts the messages on the inbox.
- The standard output and error of the worker go to `.mutate-cache/workers/N.log`. The main JVM keeps their last lines.
- A worker that loses its connection halts. The main JVM ends the worker from a shutdown hook.
- Behind a hidden option. One worker gives the same outcomes as the run in one JVM.
