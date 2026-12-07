---
id: MC-0082
title: "Record the time of each mutant and the baseline in the EDN report"
status: Next
labels: ["report"]
created_date: "2026-12-07"
updated_date: "2026-12-07"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The EDN report has the time of each target and of the run (MC-0069) and of each test namespace (MC-0079), but not the
time of each mutant or of the baseline. The baseline time is only on the console. So a report cannot show which
definitions or mutants cost the most, and a comparison of two runs, such as before and after MC-0079 or night after
night (MC-0024), needs a wrapper around the runner. ADR 0010's measurements used such a wrapper.

### Fix

- Each mutant that runs gets `:ms`: the time from loading the mutant to putting the original back. A mutant reused from
  the cache did not run, so it has no `:ms`.
- The report gets `:baseline-ms`, the time of the baseline, or nothing when no baseline ran.
- The HTML page shows the time of each definition in its table: the sum of its mutants that ran.
- The console does not change.
- The cache does not store the times.
- Always on, with no option: one number per mutant costs little, and tools that do not need it ignore the key.

### Notes

- Tests that compare whole reports ignore `:ms` and `:baseline-ms`, as they ignore `:duration-ms`.
- Do this before MC-0024, so the nightly run can show the slowest definitions and compare runs.

<!-- SECTION:DESCRIPTION:END -->
