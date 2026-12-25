---
id: MC-0154
title: "Drop a handoff mutant by its place too"
status: Idea
labels: ["bug", "cache"]
priority: medium
dependencies: []
created_date: "2026-12-25"
updated_date: "2026-12-25"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`handoff-stop` in `src/mutacio/main.clj` drops the handoff mutant's cached outcome by its id only. `cache/forget!` also
matches an outcome by its place, which `--iterate` uses, but the handoff gives it no place. When a definition moved, the
old cache can hold the same mutant under its old id, and that outcome survives the drop.

### Evidence

The astra review of the MC-0146 change reproduced it: a mutant moved from line 2 to line 3, a `--fresh` run got stuck
and failed to record its timeout, and the command's file check threw. The run exited 2 with no cache warning, and the
next `--iterate` run reused the old outcome. Giving the place made the drop work. It was there before MC-0146.

### Fix

Carry the handoff mutant's `:place` next to its id, and pass both to `forget!`.

### Acceptance checks

- [ ] A test: a moved mutant's old outcome is dropped by its place after a handoff stop.

### Origin

The astra review of the MC-0146 change, 2026-12-25.

<!-- SECTION:DESCRIPTION:END -->
