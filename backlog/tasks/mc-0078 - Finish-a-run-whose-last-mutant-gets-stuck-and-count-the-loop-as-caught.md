---
id: MC-0078
title: "Finish a run whose last mutant gets stuck, and count the loop as caught"
status: Done
labels: ["run", "cache", "bug"]
priority: high
created_date: "2026-12-04"
updated_date: "2026-12-04"
references:
  - https://github.com/olecve/mutacio-clj/pull/28
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A mutant whose test thread still runs after the timeout makes the run stop with exit code 2, since the thread would
disturb every later mutant. The cache keeps the finished outcomes and runs such a mutant last next time, but never
reuses its outcome. So when the stuck mutant is the last one, every run ends with exit code 2, though no mutant is left
for the thread to disturb, and a gate on the exit code can never pass. The advice "Fix the loop, or raise --timeout"
points at the code, but the loop exists only in the mutant.

On 2026-12-04, on a consumer project, a `filter -> remove` mutant of a work-list loop pushed a node back on its stack
and never ended, even with `--timeout 300000`. The second run reached all 10 mutants (9 killed) and stopped on that one
with exit code 2, as every later run would.

### Fix

- When a stuck mutant is the last one to run, with no mutant unreached after it, record it as timed out and stuck, and
  do not stop the run. The exit code follows the usual rules: a timeout counts as caught.
- The cache reuses a stuck timeout under the same key, as a caught mutant. `--fresh` runs it again.
- The report says that an endless loop in a mutant is expected and counts as caught, and names `--timeout` only for
  tests that are slow. When other mutants are left, the run still stops, as now.
- Tests: a run whose last mutant loops ends with exit code 1 or 0 and lists it as timed out; a second run with the same
  key reuses it; a loop that is not last still stops the run.

### Notes

Running such a mutant again in a worker JVM that can be ended, and going on with the run, is MC-0010, which the worker
JVMs of milestone m-0 make possible. Feedback from an agent run of v0.1.4 on a consumer project.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- Pass whether later batches or targets have mutants left to the batch runner. A stuck final mutant stays a timeout with
  `:stuck? true`, without a stop reason. Restore errors and file changes still stop the run.
- Reuse stuck timeouts under the same cache key. Keep timeouts as caught outcomes with `--iterate`. `--fresh` runs them
  again. A stopped run keeps the loop's caught outcome and runs the other mutants next time.
- Use the same plain loop advice on the console and the HTML page. Explain that an endless loop in a mutant is expected
  and caught. Name `--timeout` only for slow tests.
- Add real runs for final loops with and without gaps, cache reuse, fresh and iterate, later batches and targets, and
  child JVMs. Release and join looping test threads after each scenario.
- Update the timeout, cache and exit-code docs.

## Verification

- `clojure -M:test`: 427 tests, 1,469 assertions, no failures or errors.
- Six regression scenarios fail against the original source: 21 failed assertions, no errors. They cover final loops
  with and without gaps, reuse without tests, iterate after a source change, the final target, and a child JVM.
- `clojure -M:cljfmt check src test test-projects`: passed.
- `clojure -M:clj-kondo --lint src test test-projects`: no errors or warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed.
- Mutation checks used every test namespace, then only the target's own test namespace with `-t`. All used `--fresh`.
  - `mutacio.main`, `-d mutate-source -d mutate`: 29 of 29 killed in each run.
  - `mutacio.report`, `-d test-run-note -d print-report`: 35 of 35 killed in each run.
  - `mutacio.html`, `-d source-view`: 27 of 27 killed in each run.
- No mutant survived or needed only another namespace's tests to catch it. The report's existing skip of `first -> last`
  stays: any survivor is a valid example. The runner and cache remain excluded by their namespace skip reasons.
- Deleted `.mutate-cache/` after the checks. No open work remains for this task.
