---
id: MC-0093
title: "Split the first stage inside a namespace without once fixtures"
status: Done
labels: ["run", "performance"]
priority: high
created_date: "2026-12-08"
updated_date: "2026-12-08"
references:
  - https://github.com/olecve/mutacio-clj/pull/42
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The staged plan checks of MC-0088 (ADR 0017) cut the nightly run of most targets to seconds: `mutacio.forms` went from
1269 s to 6 s. But `mutacio.main` still took 1528 s, of which 1334 s were plan checks (nightly run of 2026-12-08). Its
selected tests are mostly in one namespace, `mutacio.main-test`, which holds fast unit tests and slow end-to-end tests.
The first stage keeps a namespace group whole, so for `main` it is the whole namespace, and there is one stage, as
before MC-0088.

### Fix

Keep a namespace group whole only when the namespace has `:once` fixtures, which `clojure.test/test-vars` runs around
the group. A namespace without them can be split, so the first stage holds its fast tests. ADR 0017 already says that a
namespace group stays whole "when its once-fixtures need it".

<!-- SECTION:DESCRIPTION:END -->

## Implementation

The first-stage budget keeps a namespace group whole only when its loaded namespace metadata has nonempty
`:clojure.test/once-fixtures`. Other groups split into individual tests in the existing selected order. The test runner
still calls `test-vars` once per namespace group in each stage. The reference describes the split; ADR 0017 is
unchanged.

## Verification

- Four isolated tests cover a namespace without fixtures, `:each` fixtures, `:once` fixtures, and staged outcomes equal
  to `-a` in the staged-plan project. The outcome test also checks the order through expansion and later stages. Against
  main, the three splitting scenarios give six assertion failures; the updated timeout test adds one, and the
  once-fixture test passes. The timeout test checks both the first stage's limit and the full plan's summed limit.
- `clojure -M:test` passes: 545 tests, 2184 assertions, zero failures or errors. `cljfmt check` passes after
  `cljfmt fix`; `clj-kondo` reports zero errors and warnings. Markdown uses Prettier 3.9.9 with Node v24.22.3 on `PATH`.
- Ran the requested `nice clojure -M:test:mutate mutacio.main -d run-child -t mutacio.main-test --fresh` measurement
  with `--report` on a copy of main at `fe98b40` and then in this worktree, one run at a time. An initial baseline was
  interrupted to add the report option. The sandbox rejected the priority change requested by `nice`; both completed
  measurements exited 1 because of the same survivor.

| Plan-check time | Main      | After     |
| --------------- | --------- | --------- |
| Total           | 27,521 ms | 30,072 ms |
| First stage     | 27,521 ms | 2,017 ms  |
| Full check      | Included  | 28,055 ms |

The same 12 mutant IDs have equal outcomes: 11 killed and one survivor, with no timeouts, unviable or uncovered mutants.
The survivor is `run-child/519:26/when->when-not`. It requires the full check, so total plan-check time did not improve
in this measurement. The first stage now checks five of the eleven selected tests. Reports and the comparison are in
`/private/tmp/mc0093-before.edn`, `/private/tmp/mc0093-after.edn` and `/private/tmp/mc0093-comparison.edn`. Both
`.mutate-cache/` directories were deleted after the measurements.
