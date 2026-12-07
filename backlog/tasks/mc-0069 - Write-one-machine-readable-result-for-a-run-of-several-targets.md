---
id: MC-0069
title: "Write one machine-readable result for a run of several targets"
status: Done
labels: ["report", "cli"]
priority: high
created_date: "2026-12-04"
updated_date: "2026-12-07"
references:
  - https://github.com/olecve/mutacio-clj/pull/32
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

With several targets, `-r report.edn` makes a folder named `report.edn/` with one `<target>.edn` in it for each target.
The reference says so in the paragraph on several targets, but its option table calls the option `-r FILE`, and a folder
with a file name surprises. An agent that checks a run wants to read one EDN file and look for survivors.

Agents that check a run wrote their own JSON status file for each command, and scripts that merge the EDN reports of the
targets (feedback from a consumer project, 2026-12-04).

### Fix

- One file for the whole run: for each target its exit status, counts, survivors and gaps with their ids, and duration,
  and the totals and the exit code of the run. This is what an agent or a CI step reads.

- When `-r` names a path that ends in `.edn`, write one file: a map from each target to its report, and the totals.
- A path that does not end in `.edn` stays a folder with a file for each target, as now.
- The option table says `-r PATH` and both cases. `--html` keeps one page for each target.

### Origin

Feedback from a run of v0.1.4 with 8 targets on a consumer project, 2026-12-04.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- With several targets, an `-r` path ending in `.edn` writes one run report. It keeps target order, target reports,
  summed totals, the run's exit code and elapsed milliseconds. Other paths keep one file per target. HTML stays one page
  per target.
- Target reports add `:exit` and `:duration-ms`. Both JVM modes keep stopped targets and their reasons. The parent saves
  a corrected report when a child stops without a valid report. The reference describes both paths and shows EDN.
- A folder at an `.edn` path, which an earlier version made, stops the run before it starts, with a message.
- [ADR 0015](../../docs/adr/0015-write-the-reports-of-a-run-of-several-targets.md) records the decision. It replaces the
  report rule of ADR 0010, which is now partially superseded.

## Verification

- All six new CLI or mutate scenarios fail on main's source. The added checks of a saved stopped-child report fail there
  too. The two report unit tests fail on main because their new helpers are absent.
- `clojure -M:test`: 462 tests, 1,707 assertions, 0 failures and 0 errors. Cljfmt passed. Clj-kondo: 0 errors and 0
  warnings. Prettier 3.9.9 passed for all Markdown files.
- Mutation checks started with each namespace's own tests and `--fresh`. Main killed 53/54; report killed 2/2. Only
  `mutate-in-child` needed all tests, which killed 9/10. Added saved-report assertions, then its own tests killed 10/10
  with `--fresh`. All 54 main mutants and both report mutants are killed. No timeout or unviable mutant counted as a
  kill. `usage` has no applicable operator.
- Runs were serial. The sandbox rejected `nice`'s priority change, so the checks ran at normal priority. The mutation
  cache was removed after verification.
