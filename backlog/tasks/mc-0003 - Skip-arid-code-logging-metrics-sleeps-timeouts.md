---
id: MC-0003
title: "Skip arid code (logging, metrics, sleeps, timeouts)"
status: Idea
labels: ["operators"]
created_date: ""
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Mutants in logging, metrics, Thread/sleep, timeout values and assert calls survive by design and bury the real gaps.

### Why

Google: with arid-node rules, the share of surfaced mutants developers marked useful went from about 15% to 89%
(Practical Mutation Testing at Scale, arXiv 2102.11378).

### Fix

```clojure
;; a node is arid when it is such a call, or all its children are arid
#{'log/info 'log/debug 'timbre/info 'println 'Thread/sleep 'assert ...}
```

### Notes

List skipped counts under 'not mutated, arid code'. Start with a small fixed set; make it configurable later.

### Origin

Moved from cljs-patrol CP-0061, where the runner started.

<!-- SECTION:DESCRIPTION:END -->
