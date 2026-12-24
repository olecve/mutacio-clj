---
id: MC-0144
title: "Say that the worker callback keeps the load deadline"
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

The docstring of `with-worker-process` in `src/mutacio/socket_worker.clj` (about line 284) says that loading stays
within `load-wait-ms`. It calls `f` directly (about line 338), so an `f` that ignores the remaining time it gets can
wait without a limit.

### Evidence

The astra review of PR 79 found it. It was there before PR 79.

### Fix

Say in the docstring that `f` must keep to the remaining load time it gets.

### Acceptance checks

- [x] The docstring says who keeps the load deadline after the worker connects.

### Origin

The astra review of PR 79, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
