---
id: MC-0076
title: "Say why the recording baseline failed, and try it once more"
status: Next
labels: ["run", "report", "bug"]
priority: high
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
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
