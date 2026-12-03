---
id: MC-0058
title: "Fit the default timeout to slow tests"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0062"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A mutant's tests may run 1.5 times as long as without a mutation, plus 2 s (`run/default-timeout-ms`). Tests whose time
changes a lot from run to run, such as tests that start JVM subprocesses, can pass that limit with no mutation effect:

- In a consumer project, a run stopped at the default timeout and passed only with `--timeout 120000`.
- In this repository, on 2026-12-03, `mutacio.report` alone in a new JVM had 3 timed-out mutants in `print-report` that
  one long JVM killed (ADR 0010, Outcome). The tests of `--jvm-per-target` start JVMs.

### Fix

As [ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md) decides for `--jobs` greater than 1, this is
needed:

- A mutant that timed out runs again at the end, alone, before its outcome counts. A regression test has a mutant that
  times out under the load of other workers and survives alone, and the report shows it as survived.

For the default timeout, choose one too:

- Measure the baseline of a selected plan twice, and take the slower time, or add a margin from the spread.
- Give a test that starts a process more time, from its time in the baseline.
- Say in the stop message how long the tests ran and which `--timeout` value would have been enough.

### Origin

Feedback from a week of runs of v0.1.3 on a consumer project, 2026-12-03, and our own measurement on the same day.

<!-- SECTION:DESCRIPTION:END -->
