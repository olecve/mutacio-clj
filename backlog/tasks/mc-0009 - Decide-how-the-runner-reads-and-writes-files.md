---
id: MC-0009
title: "Decide how the runner reads and writes files"
status: Idea
labels: ["code"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

cljs-patrol ADR 0013 moved its `src/` to `java.nio.file.Path` and kept `java.io` in the runner. Its Revisit when
condition, "The mutation runner moves to a project of its own", is now met.

### Why

The runner reads and writes real files and runs git, so the choice matters for its guard and its cache.

### Fix

```text
ADR 0001: keep java.io, or move to java.nio.file.Path as cljs-patrol did
```

### Notes

Record the decision as this repository's ADR 0001.

<!-- SECTION:DESCRIPTION:END -->
