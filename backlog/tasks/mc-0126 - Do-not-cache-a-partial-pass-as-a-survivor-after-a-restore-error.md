---
id: MC-0126
title: "Do not cache a partial pass as a survivor after a restore error"
status: Done
labels: ["run", "cache", "bug"]
priority: high
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-23"
references: ["https://github.com/olecve/mutacio-clj/pull/74"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When the restore fails after a middle stage, `run-mutant` in `src/mutacio/run.clj` (about line 1047) returns `:passed`
without checking the later stages. `run-batch` records that outcome before it stops, and `record-result` in
`src/mutacio/cache.clj` keeps it. The next run reuses `:passed` and never runs the later stages, so a mutant that a
later test kills is reported as a survivor. This contradicts `docs/reference.md`, which says a survivor passes every
stage.

### Evidence

The review of the MC-0120 change reproduced it with `with-more-stages {:kill-at :c}`: a good restore gives `:failed`
after stages 1, 2 and 3; a failed restore after stage 2 gives `:passed` after stages 1 and 2; a resumed run reuses
`:passed`. It holds for any restore error, with or without a message.

### Fix

Treat a passing result with unchecked stages and a restore error as incomplete: leave it out of the survivor count and
the cache, so the next run runs it again.

### Acceptance checks

- [x] A regression test with a later killing stage fails without the fix.
- [x] The next run runs the mutant again and kills it.

### Origin

The astra review of the MC-0120 change, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
