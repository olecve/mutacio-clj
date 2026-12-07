---
id: MC-0082
title: "Record the time of each mutant and the baseline in the EDN report"
status: Done
labels: ["report"]
created_date: "2026-12-07"
updated_date: "2026-12-07"
references:
  - https://github.com/olecve/mutacio-clj/pull/35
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
- The HTML page shows the time of each definition in its table, the sum of its mutants that ran, and the test time of
  each test namespace.
- The console shows no time for a mutant. It lists the slowest test namespaces after the baseline (MC-0079) only when
  one takes 20% or more of the baseline time, as a hint that a user can act on, such as with `-t` or by moving slow
  tests. When the times are spread, it prints nothing more than the baseline line.
- The cache does not store the times.
- Always on, with no option: store every time, and show it only where a person can act on it. One number per mutant
  costs little, and tools that do not need it ignore the key.

### Notes

- Tests that compare whole reports ignore `:ms` and `:baseline-ms`, as they ignore `:duration-ms`.
- Reusing the times in a later run, such as to skip the baseline (MC-0074) or to spread mutants by cost (milestone
  `m-0`), is a separate task.
- Do this before MC-0024, so the nightly run can show the slowest definitions and compare runs.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- Record whole milliseconds for mutants that ran and for the full baseline, including retries. Each target keeps the
  shared baseline time. Cached mutants have no time, and the cache stores neither time.
- Show summed mutant times by function and a small list of test namespace times on the page. List test namespaces on the
  console only at or above the named 20% threshold, slowest first, at most five.
- Update the reference, guide and report comparisons.

## Verification

- All 493 tests pass, with 1,808 assertions. Formatting, lint (zero warnings) and Prettier 3.9.9 pass.
- Each of the 12 new tests fails against main's source: 20 failures and no errors. These cover real runs, cache reuse,
  shared baselines, loading and restoration, the page, and the console threshold, including exactly 20%.
- Mutation checks against each namespace's own tests kill all 75 mutants: main 32, report 20 and HTML 23. No survivors
  or timeouts. No run with all tests was needed. The check cache was deleted.
