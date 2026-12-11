---
id: MC-0104
title: "Record the baseline in jobs and merge the records"
status: Next
labels: ["run", "cache", "tests"]
milestone: m-0
dependencies: ["MC-0060", "MC-0054"]
created_date: "2026-12-11"
updated_date: "2026-12-11"
references: []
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

- [ ] One serial job preserves calls, flags, counts, order, retries, plain fallback, timeouts and write allowances.
- [ ] Small nonmutation test projects cover split singles, each fixtures, whole once fixtures, and `test-ns-hook`. A
      hook uses namespace execution, even when it discovers but does not invoke some test Vars.
- [ ] Nested calls retain identities. Nominal counts use the inventory. Repeated timing keys merge independently of
      arrival order.
- [ ] An empty job runs no tests. No-hint, stale-hint and new-test cases assign the complete inventory exactly once.
- [ ] Retry success replaces the failed attempt. Both recording attempts and plain fallback execute only the job.
- [ ] Merge tests cover missing jobs, duplicate assignments, outside calls, hooked namespaces and uncalled recorded
      definitions. An unrecordable definition in one job is absent from the intersection, even when another job records
      calls.
- [ ] Mixed plain fallback disables selection for every target. A failed plain job produces no baseline.
- [ ] Accepted job times include fixtures. A sum at or above 600000 ms produces the serial default-limit setup error,
      even when each job passes. No baseline is returned. Failed attempts do not enter this sum.
- [ ] Sequential execution of split jobs gives the expected serial calls and conservative flags on isolated fixtures.
      Never wrap or mutate Vars concurrently in one JVM.
- [ ] Timing hints survive an edit as hints only. Corrupt hints do not change inventory, calls, pass status or reuse
      validation.
- [ ] Record grouping, merge and hint-lookup costs and hint availability after an edit. No performance gain is claimed
      from this refactor.

### Changes 2026-12-11

Created from the gap report's step 2. This takes the bounded baseline scheduling part of MC-0083. Its mutant-cost and
timeout experiments stay separate. MC-0105 adds worker JVMs after this boundary is tested.

<!-- SECTION:DESCRIPTION:END -->
