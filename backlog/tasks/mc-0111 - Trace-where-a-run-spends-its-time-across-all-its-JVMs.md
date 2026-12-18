---
id: MC-0111
title: "Trace where a run spends its time, across all its JVMs"
status: Done
labels: ["report", "run", "ci"]
priority: high
dependencies: []
created_date: "2026-12-17"
updated_date: "2026-12-18"
references:
  ["https://github.com/olecve/mutacio-clj/pull/66", "https://github.com/olecve/mutacio-clj/actions/runs/50024923113"]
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

- [x] A run with two stuck mutants reports a time for every mutant and plan check that any of its JVMs ran.
- [x] No step is counted twice, also when a new JVM reuses outcomes of an earlier one.
- [x] For each target, the steps and the named phases explain at least 95% of `:duration-ms`, or the summary shows the
      missing part.
- [x] With `--jvm-per-target`, each child's steps are in the trace, with the start counted from the beginning of the
      run.
- [x] A report that a stopped or cancelled run saved holds the trace up to that point.
- [x] The reference describes the trace, and all times are whole milliseconds.

### Origin

The nightly run of v0.1.9's code passed in 2 h 9 min, and its report could not explain most of the time, 2026-12-17.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

- Merge current-command mutant times by ID; sum plan times and append stages across restarts. Keep final outcomes.
- Keep trace details over 1000 ms; fold shorter definition steps by JVM and kind with counts, totals and slowest tests.
- Place child clocks on one command origin. Reserve distinct numbers for their baseline workers too.
- Keep worker startup and baseline work as overlapping entries; subtract only wall steps in the summary.
- Keep observations on failures and timeout snapshots, including tests without an end event. Import no cached times.
- Keep the existing cache schema, key inputs, outcomes, test order, plan stages and console text.
- Follow the implemented worker path of ADR 0019, although that record is still Proposed. Keep work apart from wall
  time.
- Follow existing shared target accounting: shared setup and baseline traces can overlap between target reports.
- Replace the task's full-run size measurement with the requested synthetic estimate; leave runtime cost to the nightly.
- The 10,000-step sample is 34,761 bytes bounded versus 1,928,829 bytes unbounded; about 193 bytes per detailed step.
- All 30 distinct hand-planted bugs failed named fast tests (34 checks with final rechecks). Every restore matched its
  original SHA-256 hash.
- Fast namespace checks pass for run, report, worker and the job summary. Main's two old shape assertions were updated.
- Code reading: regex? only compiles a pattern; its selected main tests enter CLI setup and test namespace discovery.
- Likely costs are repeated plan checks, every-test fallback, timeout retries or a handoff, rather than pattern
  compilation.
- The trace's decisions, actual test counts, slowest tests, retry flags and JVM starts distinguish those cases.
- Full suite once: 1,116 tests, 5,480 assertions; 10 failures and 17 errors in 24 loopback-dependent test vars.
- Final worker stop and guard error paths pass focused queue tests; cljfmt, clj-kondo and Prettier pass.
