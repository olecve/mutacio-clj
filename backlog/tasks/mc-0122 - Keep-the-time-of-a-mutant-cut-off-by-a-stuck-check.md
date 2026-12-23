---
id: MC-0122
title: "Keep the time of a mutant cut off by a stuck check"
status: Done
labels: ["run", "report", "timing"]
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-23"
references: ["https://github.com/olecve/mutacio-clj/pull/72", "https://github.com/olecve/mutacio-clj/pull/75"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When a later plan check gets stuck, `run-mutant` returns the mutant with the `:ms` of the stages it already ran.
`run-batch` in `src/mutacio/run.clj` drops that result and puts the original mutant in `:unreached`, so its time is
lost. The CI summary (`.github/scripts/mutation_summary.clj`) sums mutant time from the reported mutants only, so the
time is also missing there. The trace can still hold the run.

The first review round of PR 72 showed it: a 41 ms run followed by a stuck check gave no result and an unreached mutant
with no time.

A mutant whose restore fails before its later stages loses its time the same way. Since the MC-0126 change, it has no
outcome and goes to `:unreached`, so the `:ms` of the stages it ran is dropped too. Before that change, its time was
counted under a wrong survivor outcome.

### Fix

Keep the time of a cut-off mutant apart from the outcomes, and add it to the time totals. Do not score or cache the
unfinished mutant.

### Acceptance checks

- [x] A test: a mutant that ran stages before a stuck check keeps its time in the report, and is not scored or cached.
- [x] The same for a mutant whose restore failed before its later stages.

### Origin

The first review round of PR 72, 2026-12-22. The restore error case: the astra review of the MC-0126 change, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
