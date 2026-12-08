---
id: MC-0091
title: "Warn when a cached value hides mutants from the tests"
status: Idea
labels: ["run", "report"]
created_date: "2026-12-08"
updated_date: "2026-12-08"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A test namespace that computes a result once, such as `(def results (delay (analyze fixture)))`, and reads it in several
tests, computes it during the baseline. After that, a mutant in `analyze` never runs again for those tests, so they
cannot kill it, also with `-a`. A top-level `delay` in production code that loads static tables does the same for
mutants in its loader. The mutants then survive or show no coverage, though the tests would catch them.

Reported by a consumer project's isolation check, 2026-12-08. MC-0011 records the same kind of limit for a function
value that a `def` captures at load time.

### Fix

- After the baseline, find the top-level `delay`, `defonce` and `memoize` values in the test namespaces and in the
  target that a selected test reads, and that were realized during the baseline.
- For a mutant in a definition that such a value reached, say in the report and the console that its tests read a cached
  value and cannot see the mutant, as the report names other reasons today.
- Later, with MC-0011: compute the value again with the mutant, then restore it.

<!-- SECTION:DESCRIPTION:END -->
