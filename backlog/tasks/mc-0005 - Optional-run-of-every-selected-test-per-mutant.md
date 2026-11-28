---
id: MC-0005
title: "Optional run of every selected test per mutant"
status: Idea
labels: ["run"]
created_date: ""
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Each mutant's run stops at the first failing test, so the report's per-test numbers depend on test order and cannot say
which tests catch nothing.

### Why

The research says a full matrix is rarely wanted (PIT's fullMutationMatrix is academic), so keep it opt-in.

### Fix

Add an option that runs every selected test for each mutant, without the stop at the first failure. It is slower.

```bash
clojure -M:test:mutate TARGET -t TEST --every-failure
```

### Notes

Off by default. With it, the 'By test' table can show caught counts per test.

### Origin

Moved from cljs-patrol CP-0065, where the runner started.

<!-- SECTION:DESCRIPTION:END -->
