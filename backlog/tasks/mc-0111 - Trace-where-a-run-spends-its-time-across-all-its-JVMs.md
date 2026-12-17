---
id: MC-0111
title: "Trace where a run spends its time, across all its JVMs"
status: Next
labels: ["report", "run", "ci"]
priority: high
dependencies: []
created_date: "2026-12-17"
updated_date: "2026-12-17"
references: ["https://github.com/olecve/mutacio-clj/actions/runs/50024923113"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The report cannot say why a run is slow when a stuck mutant moved it to a new JVM. The final report holds the mutant and
plan times of the last JVM only. Each earlier JVM leaves one total in `:jvms`.

In the nightly run of 2026-12-17, `mutacio.main` took 88 minutes without the baseline and used four JVMs. Its report
explains 3 of them: 2.0 minutes of mutants and 0.8 minutes of plan checks.

The time stamps of the CI log fill the gap by hand. The time from the line before each definition to its own line:

| Definition           | Mutants | Minutes |
| -------------------- | ------- | ------- |
| `shared-baseline*`   | 58      | 16.0    |
| `regex?`             | 3       | 11.1    |
| `absolute-classpath` | 4       | 9.4     |
| `mutate`             | 21      | 8.9     |
| `cli-options`        | 4       | 8.8     |

These five take 54 of the 129 minutes of the whole run. Three of them have 11 mutants together and take 29 minutes. The
log does not say whether a plan check or a mutant used the time, or which test.

### Fix

1. Keep the times of every JVM. When a run goes on in a new JVM, pass on the `:ms` of each mutant, `:plan-ms` and
   `:plan-stages` that the earlier JVMs measured, and merge them into the final report. An outcome that comes from the
   cache of an earlier run still has no time. The times do not go into the cache.
2. Record a trace in the EDN report: one entry for each step, in order. A step is a baseline, a plan check stage, a
   mutant or the start of a new JVM. Each entry has the JVM's number, the start from the beginning of the run, the time,
   the definition or mutant, the number of tests that ran, and the slowest test with its time.
3. Show it in the job summary: the ten slowest definitions, with plan checks and mutants apart and the slowest test of
   each, and the time that no step explains.
4. Measure the size of the report and the cost of the trace on a full run. If the trace is large, keep only the steps
   over one second, and the count and total of the rest.

Then use one nightly run to choose what to make faster, and file that as its own task.

### Acceptance checks

- [ ] A run with two stuck mutants reports a time for every mutant and plan check that any of its JVMs ran.
- [ ] No step is counted twice, also when a new JVM reuses outcomes of an earlier one.
- [ ] For each target, the steps and the named phases explain at least 95% of `:duration-ms`, or the summary shows the
      missing part.
- [ ] With `--jvm-per-target`, each child's steps are in the trace, with the start counted from the beginning of the
      run.
- [ ] A report that a stopped or cancelled run saved holds the trace up to that point.
- [ ] The reference describes the trace, and all times are whole milliseconds.

### Origin

The nightly run of v0.1.9's code passed in 2 h 9 min, and its report could not explain most of the time, 2026-12-17.

<!-- SECTION:DESCRIPTION:END -->
