---
id: MC-0099
title: "Close three edge cases of the reused baseline"
status: Next
labels: ["cache", "bug"]
priority: low
created_date: "2026-12-10"
updated_date: "2026-12-10"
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
