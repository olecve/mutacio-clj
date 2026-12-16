---
id: MC-0063
title: "Replace a worker that hangs, crashes or runs out of memory"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0062"]
created_date: "2026-12-03"
updated_date: "2026-12-16"
references: ["https://github.com/olecve/mutacio-clj/pull/60"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A worker can hang, crash or lose its connection during loading or a baseline job. An incomplete baseline cannot support
any mutant. Later, a failed mutant worker needs bounded replacement. These phases need different failure rules.

### Fix

Deliver baseline supervision first under [ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md).
Then finish the mutant supervisor in ADR 0013.

- Bound bootstrap and loading to 5 minutes from process launch, after lock acquisition. Keep lock waits separate and
  bounded. Explicit `--timeout` keeps the baseline serial in the first release, even with `--jobs`.
- Give each try the full test limit: explicit `--timeout`, or 600000 ms by default. Start it when tests start. Restart
  it for the next try, never for each test. Restore original Var state before a second recording. Two failed recordings
  get one plain try. A passing plain try disables selection globally.
- Preserve the serial distinction: an explicit timeout can retry only when interrupted work ends within the 500 ms
  grace. A recording past the default limit or any stuck try stops setup without retry. A plain failure or timeout stops
  setup. Never divide the limit by N or use parallel wall time for mutant limits.
- Give each try a supervisor deadline of its test limit plus 10 s for preparation, wrapping, restoration, grace, cleanup
  and messages. Arm it at first-try dispatch. Restart it only for the next permitted try, from the previous try's
  completion. Messages cannot extend a current deadline.
- The total worker setup bound is the 5-minute load deadline plus the try deadlines of the slowest worker's jobs. For J
  jobs there and limit L, the maximum is `300000 + J * 3 * (L + 10000)` ms. One job can need three tries. Lock waits,
  merge, guard and publication stay separate phases. A dump gets at most 10 s, then forced shutdown gets at most 10 s.
  Failure cleanup adds at most 20 s.
- Observe connection closure and `Process.onExit`, with phase, job, worker generation and exit code in diagnostics. A
  failed, missing, stuck or timed-out baseline job, or wrong inputs, stops setup with exit code 2. Stop all baseline
  workers, publish no record and run no mutants. This is never a kill.
- The accepted job-time sum, including fixtures, must stay below 600000 ms with the default limit. Otherwise use the
  serial setup message: `The tests ran past 600000 ms before any mutation. Raise --timeout.` Do not retry failed
  baseline jobs in fresh JVMs in the first release.
- Track loaded, baseline-ready and mutant-ready separately. Accept current job records once and ignore old-generation or
  duplicate replies.
- Collect a thread dump apart from the coordinator loop, bounded to 10 s, then end the process with or without a dump.
  Keep log tails. Parent loss halts workers. Coordinate suspended-child folder liveness with MC-0068.
- Record waits, dumps, shutdown, startup/load, failed work and replacements separately from accepted job work.

For mutant workers later:

- Keep ADR 0016 and MC-0084 stuck-mutant continuation: a recovered stuck mutant counts as caught and its id enters
  `:restarts`. A recovered stuck mutant alone does not force exit 2. This resolves ADR 0013's conflicting consequence
  text for implementation.
- Reconcile its five-new-JVM limit per target with shared slots across targets. Keep no-progress detection. A failed
  restore or stuck plan keeps the existing stop rules. A stuck mutant with failed restore starts no replacement.
- Supervise first-stage and later full-plan checks separately. Send timeout updates after expansion before mutant
  deadlines begin. Test slow loading, an explicit long timeout and a worker that never sends its first plan.
- Crash retry is once, then `:crashed`. Repeated replacements without progress stop the run. Replacement workers load
  the full original inventory and consume merged coverage, without another full baseline.
- Add `-XX:+ExitOnOutOfMemoryError` and a collection usage threshold on supported heap pools. A freed memory peak is not
  an error. Retained memory above the threshold produces `:memory-error` and ends the worker. Extend result validation,
  reports, exit codes and uncached-failure handling together.
- Run mutants in workers from the start, keeping the command JVM clean. Ending a worker must also contain threads that
  stack-based detection misses.

### Acceptance checks

- [x] Death or loss during bootstrap, load or recording produces no baseline, no mutants and exit 2 within bounded time.
- [x] A successful mixed plain fallback disables selection globally. A failed plain job stops setup.
- [x] Each try gets a new full limit. With `--timeout 1000`, a recording that fails after 900 ms can retry and pass
      after another 900 ms. The supervisor does not impose a 1000 ms limit on that complete lifecycle.
- [x] An interruptible explicit timeout retains retries. A default-limit recording timeout and any stuck try stop
      without retry, with exit 2. Test the 500 ms grace and the separate 10 s supervisor margin.
- [x] Test the slowest-worker setup bound across several jobs and three tries. Messages cannot extend a deadline. Dump
      and shutdown finish within their separate limits. Failed work never enters accepted-work times.
- [x] Late/duplicate records cannot replace missing work. Thread dumps finish or expire within 10 s without blocking
      other events.
- [x] A suspended baseline child keeps its folder unavailable after parent death until it ends.
- [ ] Later mutant tests cover death mid-batch, two crashes on one id, restart limits, no progress, stuck plans and
      failed restores.
- [ ] Recovered stuck mutants keep ADR 0016 outcomes and `:restarts`. Replacement uses merged coverage without a full
      baseline.
- [ ] Staged-plan deadlines and explicit timeouts reflect the stage that actually runs. Lock waits are separate.
- [ ] Freed and retained memory peaks produce distinct behavior, correct reports and no invalid cached outcomes.
- [ ] Residual MC-0010 cases run in workers from the start. Forced termination leaves the command JVM clean. Cover a
      future executing another namespace, a preexisting thread taking a new looping task, and a virtual thread.
- [ ] Worker shutdown stops those escaped tasks, including ones with no watched namespace on their stack. Baseline
      failure in any of these cases still stops setup and never becomes a kill.

### Changes 2026-12-11

Split baseline supervision from mutant replacement. The baseline part gates MC-0105 and does not require the full mutant
supervisor. Moved MC-0010's remaining clean-main and escaped-thread cases here before closing it as absorbed. Kept ADR
0016 as the reference for a recovered stuck mutant. The original task is retained below.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes, 2026-12-16

Implemented the baseline part. Startup and load share a deadline from launch after resource reservation. Job deadlines
start before dispatch, only permitted retries renew them, and expired replies cannot revive work. The coordinator polls
active jobs. Failed setup stops all workers and publishes no baseline or mutant outcome. Process exit and connection
loss are both observed. Dumps run on a bounded diagnostic thread. Graceful exit, forced termination and I/O cleanup
share one shutdown allowance. Failed socket workers use process cleanup without another stop-write wait. Stop errors
after successful work are retained after every stop is attempted. Socket writes and rejected-connection close waits use
their remaining phase allowance. The child entry delegates its exits to code that in-JVM tests call with an injected
exit.

Reports retain failed work, locks, dumps and shutdown in whole milliseconds apart from accepted work. A requested
failure EDN report is permitted; it is not a reusable baseline. The baseline child keeps shared folder liveness and its
core reservation until process exit, including after parent death while suspended.

Choices: keep the current `--baseline-timeout`, its `--timeout` fallback and 600000 ms default. The message names the
option that set the limit. Keep explicit `--timeout` and `-a` serial. A successful retry accepts only that try's work;
failed attempts have separate times. No failed job retries in a fresh JVM. The socket entry still starts one worker; the
multi-worker coordinator is checked with fakes. Keep the existing best-effort jcmd diagnostic when it is available. Give
normal shutdown at most half of its remaining allowance so force and I/O cleanup retain time. Mutant replacement, memory
supervision and escaped threads remain open.

Verification: 35 hand-selected small faults each failed a named fast test and were individually undone. The script
verified restored source bytes. New tests cover phase and retry boundaries, three attempts across several jobs,
publication failure, failed work, bounded diagnostics and shutdown, injectable child exits, resource retention through
shutdown and exact reuse, and suspended-child liveness. The suspended-child case needs a loopback socket and real JVMs;
it is written for execution outside the sandbox. Final checks: `clojure -M:test` ran 935 tests and 4,125 assertions. Its
10 failures and 16 errors are confined to socket-dependent tests blocked by the sandbox's loopback bind denial
(`Operation not permitted`); those cases need an outside-sandbox run. The in-JVM, file-lock and other tests passed.
`clojure -M:cljfmt check src test test-projects` passed. `clojure -M:clj-kondo --lint src test test-projects` reported
zero errors and warnings. `npm exec --yes prettier@3.9.9 -- --check "**/*.md"` passed. No local mutation check was run;
CI runs it.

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

### Canceled CI follow-up, 2026-12-16

Extracted the baseline, shared-baseline and socket-worker bodies behind small timing wrappers. Their old indentation
stays intact, so unchanged logic no longer enters the changed-line check. Added direct tests for failed-job setup data,
deadline equality, pending job diagnostics, failed-work defaults, report propagation and interrupted copier cleanup.
Worker entry and bootstrap paths remain covered by in-JVM fakes.

Main tests pass short real waits, advance fake time on an empty receive and bound receive, clock and job lookups. The
job lookup bound catches loops that call neither receive nor the clock. Socket integration tests use the same guard
fixture. Checked all 18 swaps after the logged timeout in order, plus the socket baseline. The three single-worker
polling swaps at the former line 242 exhaust a stationary fake clock. The log cannot identify which consumed the
complete silent interval. Each hand probe has a 30-second outer limit and verifies the restored source hash. Of 159
distinct probes, 157 fail tests; the other two are the same equivalent poll-interval literal before and after
extraction. That literal alone now has a skip reason. Removed the unused reader-cleanup skip marker.

The changed namespaces ran 666 tests and 3,414 assertions. Their 10 failures and 16 errors belong to 23 tests that
require loopback sockets, which the sandbox denies. The shared guard fixture passed 83 fast tests and 723 assertions;
the tight coordinator loop still fails in seconds. The interrupted copier test also passes and rejects the missing-join
swap. The full suite ran once: 963 tests and 4,282 assertions, with the same 10 failures and 16 errors in those 23
socket tests. Cljfmt passed; clj-kondo reported zero errors and warnings. The six source hashes still match after all
tests.

Outside the sandbox the full suite passed: 963 tests, 4,361 assertions, no failures. Local mutation checks of the
changed lines, each against the file's own tests, killed every mutant: lock 36, main 65, transport 33, socket worker 33.

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

### Problem

A worker can get stuck, hang, crash or run out of memory. With N workers, this must not stop the run or lose an outcome
([ADR 0013](../../docs/adr/0013-supervise-the-worker-jvms.md), "Failures").

### Fix

- A deadline for each phase: 5 minutes for the start and the load, the limit of the baseline or `--timeout` for the
  first run of the tests from `:baseline-started`, with a test of slow loading and fast tests, twice the timeout of the
  run plus 10 s for a plan, with a test where `--timeout` is much longer than the tests in the coverage record, and
  twice the timeout in the `:plan` message for a mutant. A test has a worker that never sends its first plan. When a
  worker misses a deadline, a thread apart from the loop writes its thread dump to the log, with `jcmd`, or `SIGQUIT`
  when there is no `jcmd`, within 10 s. Then the worker is ended, with a dump or without one.
- The end of a worker from two signals: the end of the connection and `Process.onExit`, with the exit code in the
  reason.
- `-XX:+ExitOnOutOfMemoryError` and a collection usage threshold on the heap pools in the worker, so only memory that
  stays after a collection counts. A test has a peak that a collection frees, and no `:memory-error`. The mutant gets
  `:memory-error` and does not run again.
- A crashed mutant goes back on the queue once, then gets `:crashed`. A plan that stays stuck does not run again.
- A worker that fails before `:ready` stops the run. When its first run of the tests fails, the message points to a
  port, database or file that the workers share, and to the worker number or `--jobs 1`. After that, K new workers in a
  row with no mutant done stop it.
- Tests end a worker in the middle of a batch, crash it twice on one mutant, and make a plan stay stuck.
- Keep the rules of MC-0084 and [ADR 0016](../../docs/adr/0016-keep-a-run-going-after-a-stuck-mutant.md) for a stuck
  mutant: it counts as caught, its id goes in `:restarts`, and a target has a limit of new JVMs. The worker pool then
  replaces the new JVM of MC-0084.
