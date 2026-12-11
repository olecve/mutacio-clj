# ADR 0019: Record The Baseline In Parallel Worker JVMs

## Status

Proposed, 2026-12-11

## Context

After an edit, the baseline runs every test again. Exact reuse in
[ADR 0018](0018-reuse-the-baseline-when-no-file-changed.md) saves unchanged runs, but it does not save this work.

The measurements that led to this decision are:

- On cljs-patrol, after an edit, a run of two definitions spent 74 s in the baseline and 1.7 s in its 7 mutants.
  [MC-0103](../../backlog/tasks/mc-0103%20-%20Find-why-recording-changes-a-test-result-in-cljs-patrol.md) records this
  measurement separately from its earlier failed recordings. Removing all mutant work would save only about 2.2% of
  those 75.7 s.
- On this repository, a full baseline took 269.8 s for 642 tests, and 175.0 s of it was the 223 tests of
  `mutacio.main-test` (the MC-0074 notes at commit `12fba23`, on the branch `spike/mc-0097-namespace-graph`).
  [MC-0097](../../backlog/tasks/mc-0097%20-%20Run-again-only-the-baseline-tests-an-edit-reaches.md) also records the
  roughly 270 s cost after edits. ADR 0018 records a full baseline of 271.876 s and exact reuse of 0.324 s.
- If each namespace stays whole, the 175 s namespace limits the ideal speedup to about `270 / 175 = 1.54`. This estimate
  excludes worker startup, loading and coordination. It is not a measured parallel result.
- Plan checks once dominated the run, as
  [MC-0083](../../backlog/tasks/mc-0083%20-%20Spike-reuse-stored-times-in-later-runs.md) records.
  [ADR 0017](0017-check-a-definitions-tests-in-stages.md) now checks plans in stages. The baseline is the next measured
  cost for a small edit.

[MC-0060](../../backlog/tasks/mc-0060%20-%20Keep-plans-coverage-and-results-as-plain-data.md) provides plain coverage
and plans. [MC-0054](../../backlog/tasks/mc-0054%20-%20Share-one-baseline-across-targets.md) shares one baseline across
targets. Neither task splits recording across workers. The worker transport, loops, supervision and locks still need
implementation.

This record amends the baseline parts of three Proposed records:

- [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md): the baseline's retained state, first-worker recording, main
  ownership, guard snapshots, work skipping, command option, delivery order and baseline confirmation.
- [ADR 0012](0012-talk-to-workers-in-edn-over-a-loopback-socket.md): worker startup, `:record-coverage`, the full test
  run in each worker, first-worker `:coverage`, and the startup message sequence.
- [ADR 0013](0013-supervise-the-worker-jvms.md): baseline deadlines, readiness, setup failures, baseline state
  transitions and the claim that a replacement needs another full baseline.

Their mutant designs remain for the later phase. ADR 0017's checks and ADR 0018's exact reuse rules stay. Merging
complete jobs of the current run is different from reusing partial coverage after an edit.

## Decision

Record the baseline in parallel worker JVMs before parallelizing mutants. Use one option, `--jobs N`, from the first
release, and add `auto` later.

The parts:

- **The command.** With `--jobs N`, N worker JVMs record the baseline. Mutants still run serially in the main JVM.
  Later, the same option runs mutants in the same workers, as ADR 0011 plans. Without `--jobs`, the run stays serial.
  This remains opt-in until measurements show the same results and a gain. There is no separate baseline option.
- **Serial paths.** Keep the baseline serial with `-a` or an explicit `--timeout`, also with `--jobs`. A suite that
  needs the usual order is not isolated. An explicit timeout limits the whole suite together. Jobs that pass apart can
  exceed that limit together. For example, two isolated tests each take 700 ms. With `--timeout 1000`, separate jobs
  pass, but the full suite exceeds the limit. The first release must reject that serial baseline before any mutant runs.
  Without these options, `--jobs 1` is still a worker run. Omitting `--jobs` preserves the serial baseline path.
- **Work units.** A namespace with `:clojure.test/once-fixtures` or `test-ns-hook` stays whole. Its job uses the
  namespace runner, including the hook. Otherwise, each test is a unit, including tests with each fixtures. Pack units
  into jobs by cost, with expensive work first and a fixed order within each job. Every test in the full inventory gets
  exactly one top-level assignment. Nested test calls do not add assignments.
- **Costs.** Use stored test times from a recent baseline record as hints. Add a read-only lookup in `cache.clj` for
  compatible identities, schema, classpath and options, even after file hashes change. Use counts when times are absent.
  New or missing-time tests must get work, not a zero cost or an omission. Reuse no old calls, pass status, hook flags
  or write allowances through this lookup.
- **Loading.** Every worker loads all targets in their original order, then all test namespaces in their original order.
  Keep spec instrument recording around this load, as in the serial path. Each worker runs only its jobs, one at a time.
  Loading only assigned test namespaces could omit registrations or instrumentation.
- **The barrier.** All workers finish loading before the main JVM takes the first guard snapshot and dispatches jobs.
  Workers record all definitions of all baseline targets. They wrap the full test inventory for nested call identity,
  while the job controls top-level execution. A serial baseline becomes one full job with its existing order.
- **Completeness.** Main owns the assignment manifest. It accepts a result only for its run, job, worker slot,
  generation and inputs. It ignores late or duplicate replies. Missing jobs never count as completed work. No mutant
  runs before every job passes, the accepted-work sum passes the default baseline limit, all wrappers are removed, and
  all test work ends.
- **Next step: warm workers.** The workers talk only by messages, as actors. So a later supervisor for each worktree can
  keep fresh workers warm: JVM started and code loaded, with no test run yet. A run then leases them and does not wait
  for start and loading. After a run, its workers are discarded and the supervisor starts fresh ones in the background,
  also after an edit. No worker is reused or reloaded, so results stay those of fresh JVMs. The spike
  [MC-0106](../../backlog/tasks/mc-0106%20-%20Spike-keep-fresh-worker-JVMs-warm-under-a-supervisor.md) measures this and
  runs right after MC-0105 ships and its first baseline measurements exist, before mutant work. The spike measures main
  and worker start and loading separately. It also checks a warm main JVM with a thin command client. Its measurements
  decide whether to build either form. This sequence does not require worker loading to dominate command time.

### Merge the records

The main JVM uses a pure function to merge accepted jobs. The function checks the complete manifest before it returns a
baseline. The coordinator handles messages and worker identity before calling it.

| Field                       | Rule                                                                                                                               |
| --------------------------- | ---------------------------------------------------------------------------------------------------------------------------------- |
| `:covered :tests`           | Union test sets per `[target definition]`.                                                                                         |
| `:covered :recorded`        | Intersect across every required job. A definition counts only when every job could record it. Do not infer this set from calls.    |
| `:covered :reached-outside` | Union. Fixture calls keep the conservative every-test path.                                                                        |
| `:covered :hooked?`         | OR. One hook keeps the existing global conservative signal.                                                                        |
| `:covered :test-count`      | Count the full discovered inventory once. Do not sum each worker's loaded inventory.                                               |
| `:covered :test-ms`         | Combine accepted job observations only. Sum repeated keys from nested calls in fixed job order. Never overwrite by arrival order.  |
| `:ms`                       | Sum accepted job run times, including fixtures, for the serial work estimate.                                                      |
| Plain fallback              | Turn selection off for all targets. Set `:recorded` to `#{}` and clear incomplete calls. Keep the global count and accepted times. |
| Notes and captures          | Collect retry and fallback notes in job order. Union and sort captured-function pairs, with worker provenance for differences.     |
| Guard and command data      | Main supplies snapshots, guard provenance and its one `:baseline-command` identity. Workers supply no local allowance map.         |

Each job keeps the existing recording retry and plain fallback. A second recording replaces the failed first record. A
plain job that passes permits a baseline with selection off. Its note names the job and the full inventory count.
Automatic retry of a failed baseline job in another JVM is outside the first release.

In a worker baseline, with the default limit, the sum of accepted job times, including fixtures, must stay below 600000
ms. Otherwise, stop setup with the serial message: `The tests ran past 600000 ms before any mutation. Raise --timeout.`
Per-job success alone cannot establish this check. A serial baseline keeps its existing limit on the test thread, since
its `:ms` also holds wrapping and unwrapping. The default mutant timeout still uses serial work time, the sum of
accepted job times. It must not use parallel wall time.

### Attempts and deadlines

Use the serial baseline's rules for each job:

- Each try gets the full test limit: explicit `--timeout`, or the default baseline limit of 600000 ms. Never divide it
  by N. The limit starts when that try starts running tests. It restarts for the next try, not for each test.
- A failed first recording gets one second recording after restoring the original Var state. Two failed recordings get
  one plain try. Accept only the successful recording or plain try, not the failed work.
- An explicit timeout permits the next recording or plain try only when interrupted test work ends within the existing
  500 ms grace. Thus, a first recording that fails after 900 ms and a second that passes after another 900 ms remain
  valid with `--timeout 1000`. The serial path handles explicit timeouts in this release.
- A recording that reaches the default limit stops setup without another try. A stuck try also stops setup without
  another try, even with an explicit timeout. A plain failure or timeout stops setup.
- A failed plain job, stuck try, crash, missing job or wrong input stops setup with exit code 2. Write no baseline
  record and run no mutants. This is never a kill.

Worker start and loading get 5 minutes from process launch, after lock acquisition. Each try also has a supervisor
deadline of its test limit plus 10 s. This margin covers preparation, wrapping, restoration, the 500 ms grace, cleanup
and result messages. Arm it when main dispatches the first try. Restart it only for the next permitted try, from the
previous try's completion. An attempt message cannot extend the current deadline. Ordinary messages do not reset it. A
worker that misses this deadline stops setup, even when it sends no result. Collect a thread dump within 10 s, then
force termination and wait at most 10 s for shutdown.

The total worker setup bound is the 5-minute load deadline plus the try deadlines for the slowest worker's assigned
jobs. With J jobs on that worker and test limit L, the maximum is `300000 + J * 3 * (L + 10000)` ms. Early stops reduce
this bound. The limit is not L for the complete job lifecycle. Lock waits stay separate and bounded. Final merge, guard
and publication are separate measured phases. Dump collection and shutdown add at most 20 s to failure cleanup.

### Compatibility

The baseline key adds `:baseline-mode`, with `:serial` or `:jobs`, to ADR 0018's full key. Use the actual baseline path:
`-a` and explicit `--timeout` select `:serial`, even with `--jobs`. Do not include N. Under the isolation contract, the
merged record does not depend on worker count. This mode is the baseline execution policy for the first release.

| Stored data                               | Reuse rule in the first release                                                                                                                                                       |
| ----------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Serial baseline, `:baseline-mode :serial` | Reuse only for the serial baseline path. It cannot serve a worker baseline.                                                                                                           |
| Merged baseline, `:baseline-mode :jobs`   | Reuse only for the worker baseline path, at any N. It cannot serve a serial baseline.                                                                                                 |
| Baseline without a mode                   | Do not reuse as a baseline. Record the full inventory under the new key.                                                                                                              |
| Mutant outcomes                           | Keep the outcome key unchanged. Reuse across baseline modes and N under its existing rules. Mutants run serially in main in both modes. Both use serial work time for default limits. |
| Timing hints                              | Permit broader matches across modes, N and changed file hashes. Keep identity, schema, classpath and option checks. A hint never establishes a pass.                                  |

Replacement JVMs after a stuck mutant and `--jvm-per-target` children receive `--jobs` and all existing baseline
options. They derive the same mode and use the same compatibility rules. ADR 0018's fresh-command rule applies:
`--fresh` reuses only a complete baseline made by the same command with a matching key. Outcomes stay fresh for each
target, while a replacement resumes its target's completed outcomes.

### Finish the baseline

The main JVM takes the final snapshot after all jobs end. In parallel mode, tests must not write in the project folder.
A detected change stops setup with a message that names the baseline and recommends private temporary folders or the
serial path. The parallel baseline learns no test-write allowances. The serial path keeps its existing allowances. A
final snapshot cannot prove that two tests never changed and restored the same file. Tests must also await their
background work and use private ports, databases and temporary folders.

After the merge, stop the baseline workers. Main finalizes the guard and stores the one complete merged baseline. Main
continues with the usual serial plan checks and mutants, without a second full baseline. The main JVM does not inherit
test state from workers. Isolated tests must prepare the state they need. Main retains its serial core share and shared
machine access throughout worker shutdown, plan checks and mutant execution. There is no release or reacquisition at
this handoff.

```mermaid
flowchart TD
  need{Need a baseline?} -- no, all outcomes cached --> cached[Finish without workers]
  need -- yes --> reuse{Exact record can be reused?}
  reuse -- yes --> reused[Reuse the whole record, start no worker]
  reuse -- no --> serial{No --jobs, -a, or explicit --timeout?}
  serial -- yes --> one[Serial baseline as one full job]
  serial -- no --> load[Start workers, load all targets and tests in original order]
  load --> barrier[All workers loaded, main takes the first snapshot]
  barrier --> jobs[Dispatch disjoint baseline jobs, wait for all test work to end]
  jobs -- any job fails or is missing --> stop[Stop setup, no record and no mutants]
  jobs -- every job passes --> limit{Accepted-work sum below default limit?}
  limit -- no --> stop
  limit -- yes --> merge[Main checks completeness and merges records]
  merge --> endworkers[Stop baseline workers]
  endworkers --> snapshot[Main takes the final snapshot and checks the guard]
  snapshot -- changed --> stop
  snapshot -- clean --> store[Main stores one merged baseline]
  store --> mutants[Main runs plan checks and mutants serially]
  one --> mutants
  reused --> mutants
```

Keep [ADR 0018](0018-reuse-the-baseline-when-no-file-changed.md) exact reuse, retention, validation and cache-failure
behavior. A reused baseline starts no worker. An edit still requires the whole inventory. Keep same-command `--fresh`
reuse across children, original load order, hashes, created folders and guard provenance. No partial job record becomes
reusable.

### Resources and times

Main holds its own serial core share and shared machine access from the start to the end of the run. This also applies
on exact reuse, which starts no worker. Each baseline worker takes an extra share and shared machine access under
[ADR 0014](0014-keep-mutation-runs-apart.md). Main keeps its share while coordinating workers and after they stop.
Another run cannot obtain exclusive machine access while main runs tests. Several runs, including several agent
sessions, share the cores. Later, `--jobs auto` takes only free cores within the ADR 0014 budget, counting main's share
too. Core acquisition never holds a partial worker allocation while waiting for more. After a bounded core wait, main or
one worker may proceed without a core lock and report that fallback. Shared machine access is still required before
loading or tests. Its bounded wait can fail only by stopping setup with exit code 2. Main and each worker must block
another run's exclusive timeout retry, even without a core lock. Baseline children keep the project folder unavailable
after parent death. Sharing worker JVMs between runs stays outside this milestone, in MC-0073.

Record main wall phases in whole milliseconds under `:baseline-stages`: worker start and load, dispatch and wait, merge,
guard and write. Keep cache lookup, both snapshots and bounded shutdown visible in these phases. Keep `:baseline-ms` as
elapsed baseline time. Record worker and job times separately as work sums with their identities. Their intervals
overlap. Never subtract their sum from main wall time to derive `:other-ms`. Include scans, retries, wrapping, tests,
fixtures, unwrapping, message handling and lock waits in the appropriate times. Failed attempts count as current work,
but not as accepted test times or the accepted-work timeout estimate. Update EDN reports and the CI timing table. Show
test-work shares separately from elapsed time. Scheduling times remain baseline data. New report phase times do not
enter the cache, as `CLAUDE.md` requires.

## Options

### Record by namespace only (rejected)

- Good, because namespace execution preserves hooks and fixtures with little scheduling logic.
- Good, because it provides a small transport probe.
- Bad, because the roughly 175 s namespace limits the gain on this repository.
- Bad, because more workers cannot divide that namespace. This loses to single-test units for the stated bottleneck.

### Record by namespace and single tests (chosen)

- Good, because eligible tests in the dominant namespace can run in separate JVMs.
- Good, because hooks and once fixtures retain namespace execution.
- Good, because every test still runs without dependency guesses or stale coverage.
- Bad, because jobs need a manifest, a conservative merge and a barrier.
- Bad, because metadata alone does not prove isolation. Each fixtures and repeated loads can erase the gain.

### Record in the first worker only, as ADR 0011 states (rejected)

- Good, because one recording already has a complete baseline shape.
- Good, because it avoids a merge and changed baseline test order.
- Bad, because baseline time stays serial. Parallel mutants save little in the measured small-edit run.
- Bad, because other workers wait for the slowest phase before they receive useful work.

### Keep a warm runner, MC-0080 (deferred)

- Good, because it could also avoid JVM startup and namespace loading.
- Bad, because reloads need rules for stale vars, registrations, threads and instrumentation.
- Bad, because a managed persistent process adds retained-state risks before the current baseline cost is divided.

### Keep fresh workers warm under a supervisor, MC-0106 (next step)

- Good, because a matching warm pool saves worker start and loading when a baseline must run.
- Good, because each run still gets fresh JVMs loaded from the current files, so results equal a cold run.
- Bad, because warm workers do not remove main's own start and loading. That costs about 5 to 6 s on a cljs-patrol run
  with nothing to do and most of a short `-t` run. Those runs may start no baseline worker.
- Bad, because a supervisor process must be found, kept apart per worktree, limited in memory and stopped when idle.
- Bad, because saving main's cost needs a warm main JVM too, with a thin command client. Measure main and workers
  separately. Parallel baselines are the chosen delivery order, not a technical requirement for this saving.

### Rerun only what an edit reaches, MC-0097 (rejected for now)

- Good, because an edit could require fewer tests.
- Bad, because the saved attempts missed macros, load-time values, dynamic loading, registrations, classes and readers.
- Bad, because safe fallbacks required full baselines on the measured projects. Incomplete calls can give false
  survivors.

## Consequences

- Baseline gains can ship before mutant scheduling, isolated mutant timeout retries or the full mutant supervisor.
- One command option covers both phases as they ship. The serial path remains the default and the isolation escape.
- Every worker pays full namespace loading and local capture scanning. Main also stays resident and loads code for
  mutants. Resource measurements must include main, workers and child JVMs that tests start.
- The baseline passes only with the complete current inventory. Any plain fallback turns selection off globally.
- Sum of accepted job times is an initial serial work estimate. Contention, fixtures and warming can change its error.
- No gain or result parity is established by this proposal. Cold loading or shared state can prevent a useful gain.

## Confirmation

Before this record becomes Accepted:

- Fixture tests show serial behavior as one job, split singles, each fixtures, whole once fixtures, hooks, nested calls
  and empty jobs. Empty jobs run no tests. The manifest assigns the full inventory exactly once.
- Merge tests cover intersection with an unrecordable definition, outside calls, mixed plain fallback, retry
  replacement, nested timing keys, missing jobs and late or duplicate replies. EDN messages contain no Vars, threads or
  guard atoms.
- Serial and worker baselines give the same test membership and calls on this repository and cljs-patrol. Flags, hooks,
  fallback and timeouts remain conservative. Compare the later serial mutant IDs, outcomes and `killed-by`. Investigate
  every difference. Test `-a` with order-dependent tests and no baseline workers.
- Load registrations and spec instrumentation match serial behavior. Test worker loss during load and recording, stuck
  or failed jobs, input mismatch, parent death, bounded shutdown and folder ownership with a suspended child. Each setup
  failure produces no baseline write, no mutants and exit code 2.
- Parallel project writes stop setup. Serial allowances and unchanged reuse retain hashes, folders and guard provenance.
  Exact reuse starts no worker, including same-command fresh reuse in replacement children and later targets.
- Test the compatibility table: serial and jobs records never cross modes, while jobs records can cross N. Outcomes
  retain their key and existing reuse rules. Children receive `--jobs`. Preserve whole-input reuse and allowance checks.
- With `--jobs 2 --timeout 1000`, two isolated 700 ms tests use the serial baseline and stop setup before any mutant.
  Separate jobs could pass. The whole suite cannot. Test the default accepted-work sum at and above 600000 ms too.
- Test each try's restarted limit, the 900 ms failed recording followed by a 900 ms pass, and the total setup bound.
  Default-limit timeouts and stuck tries stop without retry. Explicit interruptible timeouts retain serial retries. Lock
  waits stay separate. Accepted-work estimates cannot use shorter parallel wall time.
- Another run requests exclusive machine access during baseline-worker shutdown and during exact reuse. Main's serial
  allocation blocks it through plan checks and mutant execution. Test bounded waits and the one-core fallback.
- Each performance comparison uses 5 runs per mode on the same machine and commit. Compare medians. Count a gain only
  when it exceeds the larger of the two ranges (slowest minus fastest run) of the two modes. Keep all five times.
- Measure serial and jobs 1, 2 and 4 after an edit, with fresh runs and unchanged reuse. The first release includes a
  measured two-worker run with eligible `mutacio.main-test` singles. Record baseline wall time, complete command time,
  worker start/load, scan, fixtures, job durations, idle time and peak total RSS.
- Compare namespace-only scheduling with hybrid units. Compare historical costs with count balancing. Test absent hints,
  stale hints and new tests. Measure worst worker, sum of work, dispatch bytes and parse time, merge, guard, write and
  duplicated startup. Choose defaults only from measured parity and gain.
- Main wall stages reconcile with `:baseline-ms`. Worker work stays separate, with no negative `:other-ms` or work
  percentages presented as elapsed shares. The reports and CI timing table show the distinction.

## Implementation

1. MC-0104: explicit jobs, fixture-aware units, packing, timing hints and pure merge in one JVM. No new JVM.
2. MC-0068 folder part, MC-0061 baseline loops, MC-0062 socket transport, and MC-0063 baseline supervision. Drive the
   in-JVM transport sequentially to avoid concurrent Var wrapping.
3. MC-0068 core and shared machine locks, then MC-0105: opt-in parallel baselines and serial mutants.
4. MC-0064 first baseline measurements and job packing comparisons at 1, 2 and 4 workers.
5. MC-0106 immediately after MC-0105 ships and those first measurements exist. Measure warm workers and a warm main JVM
   separately. The spike's measurements decide whether to build them. Continue mutant work after the spike.
6. MC-0061 and MC-0062 mutant messages, MC-0063 mutant supervision, MC-0068 exclusive retry, MC-0077 and MC-0016. Keep
   the baseline workers for mutants at that stage. Include staged plan checks in batch costs and deadline events.
7. MC-0064 mutant and end-to-end measurements. Accept or revise the mutant ADRs from those results separately.

## Revisit when

- Two baseline workers save no command wall time after startup, loading, guard and merge costs.
- Once fixtures, hooks or one test set the measured floor despite more workers.
- Worker and serial records or outcomes differ under the isolation contract.
- Accepted-work timeout estimates cause timeouts that a serial full-suite run does not cause.
- MC-0105 ships and its first measurements exist. Run MC-0106 immediately, before mutant work, regardless of which cost
  dominates. Use the spike's measurements to decide whether to build warm workers or a warm main JVM.
- MC-0097 demonstrates complete dependencies and a useful gain after edits.
- Parallel mutants ship. Then retain workers, distribute merged coverage and measure both phases under the same option.
- Overlapping runs spend most of their time waiting for cores. Then measure whether MC-0073 would justify shared
  workers.

## More Information

- The baseline stages and cljs-patrol measurements:
  [MC-0102](../../backlog/tasks/mc-0102%20-%20Time-each-stage-of-the-baseline.md).
- The recording identity issue and local scan:
  [MC-0103](../../backlog/tasks/mc-0103%20-%20Find-why-recording-changes-a-test-result-in-cljs-patrol.md).
- The new work: [MC-0104](../../backlog/tasks/mc-0104%20-%20Record-the-baseline-in-jobs-and-merge-the-records.md),
  [MC-0105](../../backlog/tasks/mc-0105%20-%20Record-the-baseline-in-parallel-worker-JVMs.md), and
  [milestone m-0](../../backlog/milestones/m-0%20-%20parallel-worker-jvms.md).
- The recording API, grouping and timeout consumers: `coverage`, `baseline`, `first-stage-tests` and `check-stage` in
  [`run.clj`](../../src/mutacio/run.clj). Main owns `shared-baseline` in [`main.clj`](../../src/mutacio/main.clj). Exact
  record storage is in [`cache.clj`](../../src/mutacio/cache.clj).
- The read-only gap analysis used commit `f9ddffb015314dc3395b418674d329645aca7bec` on 2026-12-11. It gave the merge
  table, risks and staged delivery checks. It ran no suite or parallel benchmark.
- Deferred work: [MC-0073](../../backlog/tasks/mc-0073%20-%20Let-runs-talk-to-each-other-and-share-worker-JVMs.md),
  [MC-0080](../../backlog/tasks/mc-0080%20-%20Keep-a-runner-alive-between-runs.md), and
  [MC-0097](../../backlog/tasks/mc-0097%20-%20Run-again-only-the-baseline-tests-an-edit-reaches.md).
