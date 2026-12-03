---
id: MC-0055
title: "Close the gaps of the first full run"
status: Done
labels: ["tests"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references:
  - https://github.com/olecve/mutacio-clj/pull/16
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

On 2026-12-03, the first full run of our own code, `clojure -M:test:mutate --fresh` on commit `a16925f`, found gaps in
the code of MC-0006:

- `forms/namespace-skip` had 4 survivors: `and -> or` where it finds the `ns` form, `first -> last` on the `ns` form and
  on the attribute map, and `false -> true` on `*read-eval*`.
- `report/totals-sentence` had a `body -> nil` mutant that only a test of `main_test` killed.
- The run stopped at `main/output-file`: its `when -> when-not` mutant made a test with no `--html` write
  `mutacio.fixtures.target.html` and `mutacio.fixtures.other.html` into the working directory, and the file guard
  stopped the run.

### Fix

- Tests for `namespace-skip`: a list before the `ns` form, two `ns` forms, and `#=` in the `ns` form, which must not be
  read. A skip marker on the `first` of the attribute map: Clojure takes one attribute map, and the other parts of an
  `ns` form are lists.
- A test of `totals-sentence` in `report_test`.
- `output-file` threads the path with `some->`, so no mutant gives a path with no folder.

<!-- SECTION:DESCRIPTION:END -->
