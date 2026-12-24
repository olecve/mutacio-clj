---
id: MC-0143
title: "Describe retries across stages in run-mutant"
status: Done
labels: ["docs"]
priority: low
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/79", "https://github.com/olecve/mutacio-clj/pull/80"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The docstring of `run-mutant-stage*` in `src/mutacio/run.clj` (about lines 957 to 959) describes retry facts that add up
over several runs. `run-mutant-stage*` returns them only for its own call. `run-mutant` (about lines 1049 to 1053) adds
them up when a successful retry leads to a larger plan.

### Evidence

The astra review of PR 79 found it. It was there before PR 79.

### Fix

Move the part about retries across stages to the docstring of `run-mutant`.

### Acceptance checks

- [x] Each docstring describes only the retry facts that its own function returns.

### Origin

The astra review of PR 79, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
