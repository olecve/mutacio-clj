---
id: MC-0078
title: "Finish a run whose last mutant gets stuck, and count the loop as caught"
status: Next
labels: ["run", "cache", "bug"]
priority: high
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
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
