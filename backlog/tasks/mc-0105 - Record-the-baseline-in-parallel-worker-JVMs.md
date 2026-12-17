---
id: MC-0105
title: "Record the baseline in parallel worker JVMs"
status: Idea
labels: ["run", "cli", "report", "tests"]
milestone: m-0
dependencies: ["MC-0104", "MC-0062", "MC-0068"]
created_date: "2026-12-11"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A run after an edit still pays for every baseline test. A cljs-patrol run after an edit spent 74 s on the baseline and
1.7 s on the mutants of two definitions, as recorded in
[MC-0103](mc-0103%20-%20Find-why-recording-changes-a-test-result-in-cljs-patrol.md). MC-0104 defines jobs and merge.
MC-0062 supplies transport. Neither runs a baseline concurrently across JVMs.

### Fix

Deliver the first useful parallel phase in
[ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md).

- Add `--jobs N` for N baseline worker JVMs. Keep mutants serial in main. There is one public option from the start.
  Later MC-0016 uses it for mutants in the same workers. `auto` comes later, from free core locks. Without `--jobs`, use
  the serial path. `-a` and explicit `--timeout` keep the baseline serial, even with `--jobs`. An explicit limit applies
  to the whole suite together. Two isolated 700 ms tests can pass apart but exceed `--timeout 1000` together.
- Use MC-0062's socket transport for MC-0104 baseline jobs. Do not start whole mutation commands as workers. Main alone
  owns the manifest, baseline store, outcome cache, progress and user reports.
- Check cached outcomes and exact ADR 0018 reuse before worker startup. Reuse starts no baseline worker and runs no
  warmup suite. Preserve same-command fresh reuse, original targets and tests, write hashes, folders and guard
  provenance. Add `:baseline-mode :serial` or `:jobs` to the baseline key, using the actual path. Do not include N:
  isolated merged records do not depend on it. Serial and jobs baselines cannot cross modes. Records without a mode
  require a full baseline. Keep the outcome key unchanged. Mutants run serially in main in both modes, with serial work
  time as the default timeout basis. Forward `--jobs` to stuck-mutant replacements and `--jvm-per-target` children. Keep
  ADR 0018's fresh-command rule. Timing hints may cross modes and N because they never establish a pass.
- Load all targets in original order, then all test namespaces in original order, in every worker. Keep instrument
  recording and local capture scanning. Send load completion before any job starts. Main takes the first snapshot at the
  load barrier, then dispatches disjoint jobs.
- Make all eligible `mutacio.main-test` tests available as single-test units. Keep once fixtures and hooks whole. Use
  historical costs or count balancing as MC-0104 defines. A worker runs one job at a time.
- Accept records only for the assigned run, worker slot, generation, job and input identity. Ignore late and duplicate
  replies. A missing or failed job stops setup with exit code 2. Write no partial baseline, run no mutants and report no
  kill. No automatic baseline-job retry in a new JVM yet.
- Wait for all jobs, removed wrappers and ended test work. Purely merge in main, stop the workers and take the final
  guard snapshot. Tests must not write in the project folder. A detected change gives a clear baseline setup message.
  Keep serial allowances. Main stores the one complete record and runs ordinary serial plan checks and mutants.
- Keep accepted-work sum as the default full-suite timeout basis, including fixtures. Require it to stay below 600000
  ms. Otherwise stop setup with the serial message: `The tests ran past 600000 ms before any mutation. Raise --timeout.`
  Do not use parallel wall time. Any plain fallback turns selection off for all targets.
- Record main wall phases in `:baseline-stages`: worker start/load, dispatch/wait, merge, guard and write. Include
  shutdown, snapshots and key lookup. Keep worker/job times and recording stages as separate work sums with identities.
  Include message bytes and parse cost, fixture-inclusive job costs, captures, retry work and lock waits. Update EDN
  reports, work-share labels and the CI timing table.
- Account for resident main, workers, explicit heaps, GC/compiler threads and JVMs that tests start. Baseline workers
  take extra core shares and shared machine access. Main holds its own serial share and shared machine access from start
  to end, including exact reuse and worker shutdown. No reacquisition is needed before serial plan checks or mutants.
  Keep waits bounded and separate from load or test deadlines. On a bounded core-wait fallback, shared access remains
  required. Failure to acquire shared access within its bound stops setup with exit 2.

### Delivery gates

The MC-0068 dependency includes its folder exclusion and child-liveness part before real workers run. Its core budget
and shared machine lock also gate concurrent baseline delivery. The later exclusive timeout-retry path does not gate
this task.

The baseline portion of MC-0063 is required: bounded bootstrap, load and job waits, process/connection failure, bounded
shutdown and parent-loss handling. Its full mutant replacement and memory-error outcomes do not gate this task.

Use ADR 0019's per-try rules. Each try gets explicit `--timeout`, or 600000 ms by default, starting when tests start.
The limit restarts for the next try. Permit at most two recordings, then one plain try. Restore original Var state
before the second recording. An interruptible explicit timeout can retry after the 500 ms grace. A default-limit
recording timeout or any stuck try stops setup without retry, with exit 2. Plain failure or timeout also stops setup.
Explicit timeouts stay on the serial path in this release.

Worker start and loading get 5 minutes from process launch after locks. Each try's supervisor deadline is its test limit
plus 10 s for preparation, wrapping, restoration, grace, cleanup and messages. Arm it at first-try dispatch. Restart it
only for the next permitted try, from the previous try's completion. Messages cannot extend it. Total worker setup is
bounded by the load deadline plus the try deadlines for the slowest worker's jobs. For J jobs there and limit L, the
maximum is `300000 + J * 3 * (L + 10000)` ms. Lock waits stay separate and bounded. Merge, guard and publication stay
separate measured phases. A failure dump gets 10 s, then forced shutdown gets 10 s. Never divide a limit by N.

Preserve ADR 0018's exact whole-input reuse, validation and cache-failure rules. This task does not depend on MC-0077,
MC-0016, a daemon or cross-run worker sharing.

### Acceptance checks

- [ ] Jobs 1 and 2 give serial test membership and calls on isolated fixtures, with conservative flags and global
      fallback. Tests cover hooks, once and each fixtures, nested calls, full load order, registrations and spec
      instrumentation.
- [x] No `--jobs`, `-a` and explicit `--timeout` preserve serial baseline behavior. An order-dependent fixture with `-a`
      starts no baseline workers.
- [x] Regression: two isolated tests each take 700 ms. With `--jobs 2 --timeout 1000`, the serial baseline rejects their
      combined run before any mutant, with exit 2 and no record. Separate jobs would pass. Cover a definition that uses
      `:every`, since its plan has no separate full-suite check.
- [ ] Each try gets its full limit. With `--timeout 1000`, a recording that fails after 900 ms can retry and pass after
      another 900 ms. A stuck try and a default-limit recording timeout stop without retry. Test grace, supervisor
      margins and the slowest-worker setup bound. Ordinary messages cannot extend a deadline.
- [ ] Current worker/job identity accepts each assignment once. Late replies, duplicates and input mismatches cannot
      complete a missing job.
- [ ] A failed plain job, stuck recording, crash, lost connection or deadline writes no record and starts no mutant.
      Parent death and a suspended baseline child keep the folder unavailable until all run processes end.
- [ ] Project writes stop parallel setup, with no mutant-id blame. Serial writes keep their allowances. Workers finish
      background work and stop before the final snapshot and publication.
- [ ] The merged record survives EDN storage and exact reuse, including global fallback. Reuse starts no worker.
      Same-command `--fresh` children reuse only their command's complete record. Test both modes, cross-mode rejection,
      jobs reuse across N, records without a mode, unchanged outcome keys and `--jobs` forwarding to both child paths.
- [ ] Another run requests exclusive access during worker shutdown and during exact reuse. Main's retained serial
      allocation blocks it through plan checks and mutants. Test bounded waits and the one-core fallback.
- [ ] Serial mutants use accepted-work time, ordinary plan stages and the existing own-test attribution. Compare mutant
      IDs, outcomes and `killed-by` with the serial-baseline run. Explain every difference.
- [ ] Measure the first two-worker release on the same commit and machine as serial, after an edited input. Record
      full-baseline wall time, complete command time, both worker durations and peak total RSS. Each performance
      comparison uses 5 runs per mode on the same machine and commit. Compare medians. Count a gain only when it exceeds
      the larger of the two ranges (slowest minus fastest run) of the two modes. Keep all five times. Include resident
      main and child JVMs that tests start.
- [ ] Record startup/load, scan, wrapping, test bodies, fixture-inclusive job costs, unwrapping, idle/straggler time,
      message bytes/parse time, main merge, snapshots, guard, shutdown and write costs.
- [ ] Compare accepted-work sum with actual serial full-suite duration. No default limit derives from shorter parallel
      wall time. A sum at or above 600000 ms stops setup with the serial default-limit message, no record and no
      mutants.
- [ ] Main wall stages reconcile with `:baseline-ms`. Overlapping worker work never creates negative `:other-ms` or
      elapsed shares above 100%.
- [x] Keep the feature opt-in. MC-0064 compares 1/2/4 workers, hybrid versus namespace units and hints versus counts
      before a default change.

### Changes 2026-12-11

Created for the gap report's first measurable release, step 4. Baseline recording comes before parallel mutants. The
first release stops its workers after merge. MC-0016 later retains them for mutants under the same `--jobs` option.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

- Jobs stay opt-in and fixture-aware. Explicit timeouts and all-tests mode stay serial to preserve their semantics.
- Workers reserve private core shares together and start concurrently; main retains its share for serial mutants.
- Exact reuse starts no worker. Modes stay separate, N stays out of the key, and child JVMs receive the jobs option.
- Accepted work sets limits; current baseline-timeout behavior follows the newer code rather than the proposal.
- Connected scopes share one dump-plus-stop allowance; incomplete startup cancels immediately to bound cleanup.
- Times are whole milliseconds at their sources. Overlapping connect/auth times stay per slot, including on failure.
- Each failed scope attaches only its own times, so forwarding a startup error cannot duplicate another slot.
- Failed tests show their output once, without dumps or hang hints; jobs 1 then serial checks isolation.
- Worker baselines save up to 40 frames before interrupting a timed-out test, so its project frame remains available.
- Lifecycle reasons use one line; full output follows. Tails have ten lines of at most 200 characters to stay readable.
- Diagnostics wrap the old I/O bodies to keep indentation-only lines out of the mutation check.
- Private cache, lock and temporary folders and child-specific fixture conditions keep worker-hosted tests isolated.
- Both review rounds caught hand-planted faults: 41 then 42. Every restored source matched its original hash.
- Checks: changed namespaces ran; the corrected run namespace passed 179 tests and final fast regressions passed 22.
- With real sockets, the full suite passed: 1071 tests. A `--jobs 2` run of this repository passed with the same
  outcomes as a serial run. Its baseline took 285 s, and the serial one 421 s, one run each and not a measurement.
- Open: five runs of each mode at a quiet time; ADR 0019 stays Proposed until then.
