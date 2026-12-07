---
id: MC-0072
title: "Show the progress of the whole run with several targets"
status: Next
labels: ["report"]
created_date: "2026-12-04"
updated_date: "2026-12-07"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

With several targets, the progress counter, such as `[153/210]`, counts only the mutants of the target that runs.
Nothing shows which target of how many runs, or how long the run has left. Agents start long runs in the background and
check on them from the log.

### Fix

- Before each target, a line such as `Target 3/8: my.app.core`.
- Messages printed once for each target before the shared baseline name their target, or become one line for the run.
  The first nightly runs (2026-12-07) printed `Running every mutant again, as --fresh asks.` eight times in a row, once
  for each target, with no target name.
- After the line `Baseline: … to record which tests call each function …`, a run of several targets prints nothing until
  the baseline ends, about 2 minutes on CI. Say how long the last baseline took, if the cache knows it.
- A rough time left for the run, from the times of the tests in the shared baseline (MC-0054) and the mutants done so
  far, shown with the counter.

### Origin

Feedback from a run of v0.1.4 with 8 targets on a consumer project, 2026-12-04.

<!-- SECTION:DESCRIPTION:END -->
