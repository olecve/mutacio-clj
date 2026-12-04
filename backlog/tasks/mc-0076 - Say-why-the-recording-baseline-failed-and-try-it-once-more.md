---
id: MC-0076
title: "Say why the recording baseline failed, and try it once more"
status: Done
labels: ["run", "report", "bug"]
priority: high
created_date: "2026-12-04"
updated_date: "2026-12-04"
references:
  - https://github.com/olecve/mutacio-clj/pull/27
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When the baseline that records which tests call each function fails, `run/baseline` runs the tests again without the
record, and the run goes on with every mutant running every test. Its note always says "Recording which tests call each
function made the tests fail or run too long, so every mutant runs every test and none is reported as having no
coverage." It names no test, does not say whether the tests failed or timed out, and does not say what the fallback
costs. On 2026-12-04, an agent run of a consumer project started while other heavy jobs ran; the recording baseline did
not pass, the fallback took 481 s in all, and the agent could not tell a flaky test from a load problem, so it started
the run again later on a quiet machine.

The fallback itself is right: tests that compare a stored function with its Var fail while the record wraps the
functions, and the project is fine without the record (the `stored-function` test project).

### Fix

- The note names the test that failed while the record ran, with its message, or says that the tests ran past N ms.
- The note says what the fallback costs: every mutant runs all N tests, and no mutant is reported as having no coverage.
- When the recording run fails and the plain run passes, run the recording once more before the fallback, since a
  failure under load can be flaky. Only a second failure falls back, and the note says that it failed twice. A test that
  fails only with the record, such as the `stored-function` project, still falls back.
- Tests: a recording run that fails once and then passes records the calls; one that always fails falls back with a note
  that names the test; a timeout names the limit.

### Notes

ADR 0013 gives the first run of the tests of a worker a deadline; it must leave room for this second recording run when
the parallel runs come. Feedback from an agent run of v0.1.4 on a consumer project, 2026-12-04.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- Retry a failed recording once before the plain baseline. Keep the second recording's calls and times when it passes.
- Show a recovered recording in the console, with the first failure's test and output or its time limit.
- On fallback, keep both failure reasons in the note. Name the test and show its output, or give the limit in
  milliseconds. Say that recording failed twice. Every mutant now runs all N tests, and none is reported as having no
  coverage.
- Keep the existing stops for stuck recordings, the default baseline limit, and failed or timed-out plain baselines.
- Keep the note in each target's report, page and cache through the existing note path.
- Add real test runs for recovery, repeated failures, explicit timeouts, mixed failures, and stuck recordings. Stub only
  the default 10-minute deadline and the test that inspects watched namespaces.
- Capture a timed-out test run before interrupting it. An error caused by the interrupt must not turn its timeout reason
  into a test failure. A full test run caught this race in `given-timeout-holds-for-selected-tests`.
- Update the reference and guide to explain the retry and fallback cost.

## Verification

- `clojure -M:test`: 408 tests, 1,325 assertions, no failures or errors.
- `clojure -M:cljfmt check src test test-projects`: passed.
- `clojure -M:clj-kondo --lint src test test-projects`: no errors or warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed.
- Seven selected regression tests fail with the original `main` and `run` files from `HEAD`. They cover recovery after a
  failure or timeout, persistent recording failures, both fallback reasons, and the recovered-run console output.
- Mutation tests of `main/shared-baseline`, with `-d shared-baseline --fresh`: all 15 mutants killed with all test
  namespaces, and all 15 killed with `-t mutacio.main-test`. No survivors, no-coverage results, unviable mutants or
  timeouts. `run` keeps its existing skip marker because mutating the runner can break the run.
- Removed `.mutate-cache/` after the mutation tests. No open items.
