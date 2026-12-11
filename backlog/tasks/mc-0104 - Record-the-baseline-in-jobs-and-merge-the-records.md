---
id: MC-0104
title: "Record the baseline in jobs and merge the records"
status: Done
labels: ["run", "cache", "tests"]
milestone: m-0
dependencies: ["MC-0060", "MC-0054"]
created_date: "2026-12-11"
updated_date: "2026-12-11"
references: ["https://github.com/olecve/mutacio-clj/pull/55"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`run/coverage` and `run/baseline` run the whole test suite. They cannot record one assigned part of a baseline. MC-0054
shares one record across targets, but does not partition or merge recordings. The baseline takes about 270 s here, with
about 175 s in `mutacio.main-test`. Namespace-only jobs cannot divide that cost.

### Fix

Implement the recording boundary in [ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md). Keep
this task in one JVM. Start no new JVM and add no command option.

- Give `run/coverage` and `run/baseline` an explicit job. A job describes whole namespaces or an ordered test list. The
  serial baseline is one namespace job for the full ordered namespace list, with its existing allowances. All recording
  attempts and the plain fallback run only the assigned job.
- Separate the full inventory used for wrapping from top-level test assignments. Nested tests retain their qualified
  identities. An empty test job completes without calling the all-tests path.
- Extract fixture-aware units near `first-stage-tests`. A namespace with `:clojure.test/once-fixtures` or `test-ns-hook`
  stays whole, through the namespace runner. Other tests are single units, including those with each fixtures. Preserve
  namespace and fixture semantics. Do not change ADR 0017's stage budget in this task.
- Assign every unit exactly once. Pack expensive units first into balanced jobs, with deterministic order within jobs.
  Use counts without times. Give missing-time and newly added tests a nonzero scheduling weight.
- Add a read-only timing-hint lookup in `cache.clj` for recent compatible baseline records after an edit. Match target
  and test identities, compatible schema, classpath and result options. Read existing `:test-ms` values only. An invalid
  or missing hint gives count balancing. Hints may cross baseline modes, worker counts and file hashes. A hint never
  establishes a pass. Never reuse old calls, pass status, flags or allowances as current data.
- Add a pure merge function over the full inventory, job manifest and accepted job records. Check completeness and
  disjoint assignments. Union `:tests` per definition, intersect `:recorded`, union `:reached-outside`, and OR
  `:hooked?`. Get `:test-count` from the full inventory once.
- Combine `:test-ms` only from accepted attempts. Sum repeated nested-call keys in fixed job order. Sum accepted job
  elapsed times, including fixtures, as `:ms` for the serial timeout estimate. Failed attempts contribute current work
  times, but not accepted times or coverage. With the default limit and more than one job, reject a sum at or above
  600000 ms with the serial message: `The tests ran past 600000 ms before any mutation. Raise --timeout.` A serial
  baseline, which is one job, keeps its existing limit on the test thread instead: its `:ms` also holds wrapping and
  unwrapping, so it can pass today with a sum a little above the limit.
- Any plain fallback turns selection off globally, with empty `:recorded` and no incomplete call map. Keep the full
  count, accepted times and a global note naming the job. Collect retry notes in job order. Union and sort captures,
  retaining provenance for differences.
- Reject a failed or missing job. Return no baseline and permit no cache write or mutant run. Main will later supply
  guard data and the one command identity. Do not merge worker-local guards.
- Time grouping, hint lookup, job execution, scans, retries and merge as applicable. Keep current report stage times
  separate from stored scheduling data.

### Acceptance checks

- [x] One serial job preserves calls, flags, counts, order, retries, plain fallback, timeouts and write allowances.
- [x] Small nonmutation test projects cover split singles, each fixtures, whole once fixtures, and `test-ns-hook`. A
      hook uses namespace execution, even when it discovers but does not invoke some test Vars.
- [x] Nested calls retain identities. Nominal counts use the inventory. Repeated timing keys merge independently of
      arrival order.
- [x] An empty job runs no tests. No-hint, stale-hint and new-test cases assign the complete inventory exactly once.
- [x] Retry success replaces the failed attempt. Both recording attempts and plain fallback execute only the job.
- [x] Merge tests cover missing jobs, duplicate assignments, outside calls, hooked namespaces and uncalled recorded
      definitions. An unrecordable definition in one job is absent from the intersection, even when another job records
      calls.
- [x] Mixed plain fallback disables selection for every target. A failed plain job produces no baseline.
- [x] Accepted job times include fixtures. A sum at or above 600000 ms produces the serial default-limit setup error,
      even when each job passes. No baseline is returned. Failed attempts do not enter this sum.
- [x] Sequential execution of split jobs gives the expected serial calls and conservative flags on isolated fixtures.
      Never wrap or mutate Vars concurrently in one JVM.
- [x] Timing hints survive an edit as hints only. Corrupt hints do not change inventory, calls, pass status or reuse
      validation.
- [x] Record grouping, merge and hint-lookup costs and hint availability after an edit. No performance gain is claimed
      from this refactor.

### Changes 2026-12-11

Created from the gap report's step 2. This takes the bounded baseline scheduling part of MC-0083. Its mutant-cost and
timeout experiments stay separate. MC-0105 adds worker JVMs after this boundary is tested.

### Implementation notes 2026-12-11

Built the one-JVM recording boundary. No process, command option, commit or local mutation check was added.

- `run/namespace-job` describes namespace execution in its original order. Its two-argument form separates the full
  loaded inventory from the namespaces assigned to the job. `run/test-job` describes explicit tests of one namespace.
  Empty jobs run nothing. Packed jobs contain ordered execution units as plain data.
- `run/coverage` wraps every discovered test, including unassigned nested tests. Only the job runs. `run/baseline` keeps
  recording retries, restoration, plain fallback and timeout handling within that job. Namespace-list calls keep the
  serial API and behavior. Main retains that call shape for its existing consumers.
- `run/test-inventory` describes namespaces, tests and fixture boundaries as plain data. `run/pack-jobs` shares the
  grouping rule with first-stage selection. It packs by descending cost onto the least loaded job and restores inventory
  order inside jobs. Missing times have weight one. Once fixtures and hooks use namespace execution, including a hook
  with no discovered test Vars.
- `cache/baseline-timing-hints` reads only the latest compatible test-time map. It matches schema, ordered target and
  test namespace identities, classpath and result options. It ignores source and runner hashes, execution mode and
  worker count. Ignoring the runner hash lets edits to mutacio itself retain hints. Exact baseline reuse still checks
  the entire original key. Corrupt hints fall back to an older compatible record, then to count balancing.
- `run/merge-baselines` checks the manifest and accepted records before returning a baseline. Calls union, recordable
  definitions intersect, outside calls union, hook flags OR, and counts come from the inventory. Test times and captures
  merge in manifest order, with capture provenance by job ID. A plain job clears every target's call map and recorded
  set. Its global note names the job. Missing, duplicate, malformed and failed records stop setup.
- Accepted job elapsed times include fixtures and set `:ms`. Failed attempts contribute only current work. Multiple jobs
  with the default limit must have an accepted sum below the limit. One serial job retains its test-thread limit.
- `run/plan-jobs` times hint lookup, inventory discovery and packing. `run/baseline-jobs` times validation, sequential
  job execution and merge. Per-job work and accepted times stay apart from wall phases. Reports can carry these optional
  keys, and the CI timing summary shows job work separately. The cache's existing whitelist excludes current work times.

Example after all targets and test namespaces are loaded:

```clojure
(let [nss '[example.core-test example.integration-test]
      plan (run/plan-jobs nss 2 #(cache/baseline-timing-hints cache-dir inputs))]
  (run/baseline {'example.core ["calculate"]} plan nil))
```

For externally collected records, call
`(run/merge-baselines inventory jobs [{:id 0 :baseline accepted-zero} {:id 1 :baseline accepted-one}])`. Record arrival
order does not change the result. Plain job lists get stable index IDs when they omit explicit IDs.

Verification uses new isolated tests in `run_test.clj` and `cache_test.clj`. The `baseline-jobs` project supplies each
fixtures, once fixtures, a hook with an uncalled failing test and a nested test call. The `baseline-job-retries` project
proves retries and plain fallback stay within their assignments. Pure tests cover manifest failures, conservative
merges, repeated timing keys, packing by times and counts, missing hints and the injected 700 ms + 700 ms limit case.
Hint tests cover changed source and runner hashes, compatibility, newest-record selection, corrupt records, current
lookup/grouping/merge costs and cache exclusion of work times.

A nonmutation probe wrote a real baseline key for `baseline-jobs`, appended a newline to its source file, and built the
key again. The source hash changed, exact reuse found no record, and timing hints remained available. Four sequential
jobs produced the same calls, recording flags and count as the serial job, with all six discovered tests counted. On
that small run, hint lookup took 3 ms, packing 1 ms, job execution 47 ms and merge 1 ms. Per-job work was 11, 12, 14 and
9 ms. These are check measurements, not a speedup result.

ADR 0019 is unchanged. This step keeps the existing serial key and write allowances. Worker identity validation,
`:baseline-mode` exact-reuse separation, process deadlines and parallel guard policy belong to MC-0105. The task gives
no timing weight for a missing observation; this implementation uses one millisecond, also for zero-time observations.
No performance gain is claimed.

Checks passed:

- `clojure -M:test`: 686 tests, 2853 assertions, zero failures and errors. The affected serial compatibility and
  child-JVM handoff cases also passed alone. The new report test passed alone with the whole-millisecond assertion.
- `clojure -M:cljfmt check src test test-projects`: all files formatted. Formatting fixes used cljfmt.
- `clojure -M:clj-kondo --cache false --lint src test test-projects`: zero errors and warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`, with the requested Node path: all Markdown files formatted.
- `git diff --check`: clean.

Mutation checking remains in CI. The branch and all changes remain uncommitted.

<!-- SECTION:DESCRIPTION:END -->
