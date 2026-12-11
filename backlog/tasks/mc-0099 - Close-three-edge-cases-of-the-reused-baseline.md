---
id: MC-0099
title: "Close three edge cases of the reused baseline"
status: Review
labels: ["cache", "bug"]
priority: low
created_date: "2026-12-10"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

Review round 6 of PR 47 (MC-0074, ADR 0018) found these after the merge decision. Each was reproduced with an in-memory
probe. None gives a wrong mutant outcome on the command line; two can stop a run, one costs time.

### 1. `--fresh` with a handoff runs the baseline again for each later target

- **Scenario:** a plain `--fresh` run with targets A and B. A mutant of A gets stuck, and A goes on in a new JVM, which
  gets `:fresh false`. B's child still gets `:fresh true`, so it ignores the baseline the parent just recorded and runs
  every baseline test again, and so does each later target.
- **Evidence:** `src/mutacio/main.clj` around line 87, and ADR 0018, which says new JVMs reuse the parent's record.
- **Fix:** split the two meanings of fresh: fresh mutant outcomes stay, but a child reuses a baseline recorded in the
  same command.

### 2. An empty folder that a baseline test creates

- **Scenario:** a baseline test creates `resources/generated/`, a folder that is not ignored. The guard keeps it in its
  reference but `:write-hashes` holds only files. Delete the folder between commands: the key and the allowance check do
  not see it, so the record is reused. The test then creates the folder again and the guard stops the run with
  `:files-changed`. A full baseline would create it before the guard takes its reference.
- **Evidence:** `src/mutacio/main.clj` around lines 107 to 111.
- **Fix:** store the folders the baseline created with the record, and reuse only when they exist.

### 3. A record made without the guard

- **Scenario:** a direct `mutate-source` call with a project cache and no `:guard-root` stores `{}` as its write
  allowances, even when tests write files. A later guarded call has the same key and reuses that record. A test that
  writes a file with the same bytes then stops the run. Only the Clojure API can do this, not the command line.
- **Evidence:** `src/mutacio/main.clj` around lines 132 and 133.
- **Fix:** put whether the guard ran in the record, and do not reuse an unguarded record for a guarded run.

Each fix needs a regression test that fails without it.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

2026-12-11:

- Split baseline freshness from mutant freshness with `:baseline-refreshed?`. A child gets
  `-Dmutacio.baseline-refreshed=true` only after this command has a baseline. Only `-main` reads the property and passes
  it to `run-cli`; inherited `-Dmutacio.*` properties are still removed. A person starting `--fresh` records a new
  baseline.
- After a plain handoff, the replacement and later target JVMs reuse the command JVM's baseline when the key matches.
  Later targets retain `--fresh` for their mutant outcomes. A replacement resumes the completed outcomes of its own
  target.
- In `--jvm-per-target`, all children load the same ordered baseline targets. The first child that needs a baseline
  refreshes it, and later children reuse it. No baseline is needed for a target with no mutants.
- Baseline schema 7 stores `:created-folders` and `:guarded?`. Reuse checks that every created folder still exists as a
  folder. A guarded run rejects an unguarded record. Both checks are timed in `:baseline-write-check-ms`, within
  `:baseline-ms`; no new phase or console timing is added.
- Added isolated real-run regressions for a fresh handoff and later target, fresh per-target JVMs, a deleted empty
  folder, and an unguarded API record followed by a guarded run. All four failed before the fixes and pass with them.
  The fresh tests seed prior outcomes and verify the mutants run again. Guard and cache tests cover folder kinds, record
  validation and EDN round trips; child-property tests cover forwarding and isolation.
- ADR 0018 keeps its accepted reasoning and adds a dated note. This closes reuse edge cases within its existing
  decision, so no new ADR is needed.

## Verification

- `clojure -M:test`: passed, 624 tests and 2,548 assertions, zero failures and errors. The first full run found two
  assertions that expected the previous per-target baseline and restart options; both were updated before the passing
  full run. No timing test needed a separate rerun.
- `clojure -M:cljfmt check src test test-projects`: passed after formatting with
  `clojure -M:cljfmt fix src test test-projects`. No Clojure lines were wrapped by hand.
- `clojure -M:clj-kondo --cache false --lint src test test-projects`: passed, zero errors and warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed with Node v24.22.3 on `PATH`.
- `git diff --check`: passed. No local mutation check, Codex review, commit, push or branch switch.
