---
id: MC-0004
title: "Track which operators mostly end up harmless"
status: Idea
labels: ["report"]
created_date: ""
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Some operators may produce mostly equivalent or skipped mutants, which is noise.

### Why

Google found relational and logical swaps useful most often and dropped one operator (ABS) completely (arXiv
2102.11378).

### Fix

```clojure
;; per operator: planted, caught, gaps, skipped as harmless (cljs-patrol CP-0051, done: skip markers with a reason) -> drop or demote operators that are mostly noise
```

### Notes

The skip markers with reasons (cljs-patrol CP-0051) are done.

### Origin

Moved from cljs-patrol CP-0064, where the runner started.

<!-- SECTION:DESCRIPTION:END -->
