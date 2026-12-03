---
id: MC-0064
title: "Measure --jobs and choose the default"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0016"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

[ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md) stays Proposed until a measurement confirms it,
and the run in the main JVM, without `--jobs`, stays the default until then.

### Fix

- On one commit and an idle machine, full runs with `--fresh` without `--jobs`, and with 1, 2 and 4 workers. Record the
  times, the outcomes, the `killed-by` of each mutant, the timeouts, and the memory of all processes.
- Explain each difference of an outcome.
- Write the numbers in an Outcome of ADR 0011, set it to Accepted or change it, and choose the default of `--jobs`.
- Decide the cap of a batch, and whether one mutant for each request is better.

<!-- SECTION:DESCRIPTION:END -->
