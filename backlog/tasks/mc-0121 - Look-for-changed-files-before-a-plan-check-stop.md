---
id: MC-0121
title: "Look for changed files before a plan check stop"
status: Done
labels: ["run", "guard", "bug"]
priority: high
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-23"
references: ["https://github.com/olecve/mutacio-clj/pull/72", "https://github.com/olecve/mutacio-clj/pull/76"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`run-batch` in `src/mutacio/run.clj` skips `guard/look` when a result has `:plan-stuck?`. That is right for the first
check of a definition, before any mutant ran. But a later check can get stuck after a mutant already ran one or more
stages. A mutant that wrote a project file in an earlier stage then stops the run as `:plan-stuck`, and the file change
is not found. `docs/reference.md` says a changed file stops the run.

With `--jvm-per-target`, only `:files-changed` stops the whole command, so the next target can run on the changed
project.

The two-stage plan of ADR 0017 had this with the full check. More stages (ADR 0020) make middle checks more common. The
first review round of PR 72 showed it with an in-memory run: `:plan-stuck` and no call to the guard.

### Fix

Tell a stuck first check apart from a stuck check after a mutant ran. In the second case, look for changed files, and
let a changed file win over the stuck check.

### Acceptance checks

- [x] A test: a mutant writes a file in stage 1, the check of stage 2 loops, and the run stops with `:files-changed`.
- [x] A test: a stuck first check still stops with `:plan-stuck` and does not call the guard.

### Origin

The first review round of PR 72, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
