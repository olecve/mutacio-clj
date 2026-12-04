---
id: MC-0058
title: "Fit the default timeout to slow tests"
status: Idea
labels: ["run", "bug"]
priority: high
milestone: m-0
dependencies: ["MC-0062"]
created_date: "2026-12-03"
updated_date: "2026-12-04"
references:
  - https://github.com/olecve/mutacio-clj/pull/26
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

**First part done in [#26](https://github.com/olecve/mutacio-clj/pull/26):** the default timeout, a second run of a
timed-out mutant with three times the limit, and the message. The second run alone, under the load of other runs, comes
with the parallel runs of milestone m-0 (ADR 0011 and ADR 0014).

### Problem

A mutant's tests may run 1.5 times as long as without a mutation, plus 2 s (`run/default-timeout-ms`). Tests whose time
changes a lot from run to run, such as tests that start JVM subprocesses, can pass that limit with no mutation effect:

- In a consumer project, a run stopped at the default timeout and passed only with `--timeout 120000`.
- In this repository, on 2026-12-03, `mutacio.report` alone in a new JVM had 3 timed-out mutants in `print-report` that
  one long JVM killed (ADR 0010, Outcome). The tests of `--jvm-per-target` start JVMs.

Agents now pass `--timeout 300000` by hand on every run, since they do not trust the default. On 2026-12-04, a run of a
consumer project with the default timeout had two mutants of one definition time out, a `body -> nil` and a
`filter -> remove`. A fresh run with `--timeout 300000` killed both. A timeout counts as caught, so no gap hid, but the
outcome was wrong and sent the agent to look into it.

### Fix

First, now, for every run:

- A default timeout that fits tests whose time changes from run to run, such as tests that start JVMs (one of the
  choices below).
- When a mutant times out, the report says how long its tests ran and which `--timeout` would have let them end, and
  that a rerun of the mutant with it tells a slow kill from a loop.

Then, with the parallel runs:

As [ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md) decides for `--jobs` greater than 1, this is
needed:

- A mutant that timed out runs again at the end, alone, before its outcome counts. A regression test has a mutant that
  times out under the load of other workers and survives alone, and the report shows it as survived.

For the default timeout, choose one:

- Measure the baseline of a selected plan twice, and take the slower time, or add a margin from the spread.
- Give a test that starts a process more time, from its time in the baseline.
- Say in the stop message how long the tests ran and which `--timeout` value would have been enough.

### Origin

Feedback from a week of runs of v0.1.3 on a consumer project, 2026-12-03, and our own measurement on the same day.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

The first part is ready for review:

- Selected plans use the larger of their unmutated check and the sum of their recorded baseline test times. The formula
  stays 1.5 times that time plus 2 s. An explicit `--timeout` stays exact.
- A default timeout gets one more run with three times the limit, after its threads end within the stuck grace. The
  second run decides the outcome and keeps the killing test. The far-kill check uses the longer limit. Stuck runs stop
  without a retry.
- The console and page show the limit each timed-out mutant passed and a `--timeout` value three times as large. They
  also show second runs. The cache saves their outcomes, retry flags and limits.
- The existing hash of the runner's sources invalidates old cached timeouts, also with `--iterate`. No new cache key
  field is needed.
- Runner tests cover a slow first run followed by a kill, a pass or no coverage, two timeouts, an explicit limit, a
  larger baseline time and a far kill after a retry. A full run checks that the cache reuses the second run's kill.

The second run alone at the end of parallel runs, from ADR 0011 and ADR 0014, is still out of scope.

## Verification

- `clojure -M:test`: 394 tests, 1,264 assertions, no failures or errors.
- `clojure -M:cljfmt check src test test-projects`: passed.
- `clojure -M:clj-kondo --lint src test test-projects`: no errors or warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed.
- The seven runner regressions, run against the original runner in a separate JVM, failed 20 assertions. Slow kills,
  passes and no-coverage passes stayed timed out. The selected plan ignored the larger baseline times.
- Mutation checks, with all tests and again with each namespace's own test file: `report/summarize` 14/14 killed,
  `report/test-run-note` 5/5, `report/print-report` 31/31, and `html/source-view` 28/28. No survivors or timeouts in the
  completed checks. The existing `first -> last` skip in `print-report` stays: either survivor is a valid apply example.
- The first all-tests report mutation check stopped on a stuck run after its default limit of 25,289 ms. It got no
  retry, as designed. A complete run with `--timeout 300000` killed all 50 mutants. The report's own tests and both HTML
  checks used default limits.
- `.mutate-cache/` was deleted after the mutation checks. No commit or push was made.
