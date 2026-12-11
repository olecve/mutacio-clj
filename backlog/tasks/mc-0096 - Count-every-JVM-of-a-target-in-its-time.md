---
id: MC-0096
title: "Count every JVM of a target in its time"
status: Done
labels: ["report"]
created_date: "2026-12-10"
updated_date: "2026-12-10"
references: ["https://github.com/olecve/mutacio-clj/pull/49"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When a stuck mutant makes a target go on in a new JVM (ADR 0016), the target's report comes from its last JVM, and so
does its `:duration-ms`. In the nightly run of 2026-12-08, `mutacio.main` started 4 new JVMs and the whole run took 4337
s, but the table "Where the time went" showed `mutacio.main` at 1 s. Each new JVM ran its own baseline, about 6 minutes,
and none of that time shows. This breaks the rule in `CLAUDE.md` that each phase of a run records its time.

### Fix

- A target's `:duration-ms` covers every JVM it ran in: the command's JVM up to the handoff, and each new JVM.
- The report says how long each JVM took, such as `:jvm-ms`, a vector in run order, and each new JVM's baseline time.
- The table "Where the time went" of `.github/scripts/mutation_summary.clj` gets a column for the time of new JVMs, so a
  run like this one shows where its hour went.
- The same for `--jvm-per-target`, where each target runs in a child already.

### Notes

MC-0074 (an incremental baseline) makes a new JVM's baseline short when the code did not change, which cuts most of this
time. This task makes the time visible, whatever it is.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

- Added `:jvms`, one entry per JVM in run order, with `:ms`, `:baseline-ms`, `:baseline-reused?` and `:start` (`:first`,
  `:stuck-mutant` or `:jvm-per-target`). `:duration-ms` sums their wall times. `:restarts` keeps its existing meaning.
- The command JVM includes setup and the shared baseline. A later target handed off before mutation retains its shared
  setup entry. Shared work appears for each target that used it, so target totals can overlap. The parent measures
  children through startup, execution and shutdown, including a child that crashes or must be ended.
- The summary table adds JVMs and All baselines columns. Existing baseline and phase keys still describe the last JVM.
  Times stay in the EDN reports, outside the console and cache.
- No new ADR is needed. This adds timing to the handoff in ADR 0016 and records reuse as ADR 0018 specifies.

## Verification

- Extended real-run tests for plain handoffs, restarted children, `--jvm-per-target`, and cached outcomes. They check
  entry order, start reasons, baseline reuse and summed durations.
- Added an isolated run without a handoff that checks setup is included in its single JVM entry.
- Added isolated summary-script tests for a report with five JVMs and for reports without the new keys.
- `clojure -M:test`: 614 tests, 2477 assertions, zero failures and errors. No timing test needed a rerun.
- `clojure -M:cljfmt check src test test-projects`: passed. Formatting was applied only with cljfmt.
- `clojure -M:clj-kondo --cache false --lint src test test-projects`: zero errors and warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed with Node v24.22.3 on PATH.
- No local mutation check or Codex review was run. No commit, push or branch switch was made.
