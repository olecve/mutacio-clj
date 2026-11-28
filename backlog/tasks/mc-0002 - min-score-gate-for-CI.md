---
id: MC-0002
title: "--min-score gate for CI"
status: Idea
labels: ["ci"]
created_date: ""
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Exit 1 on any survivor is too strict for a gate on a whole namespace with equivalent mutants.

### Why

Infection has `--min-msi` and `--min-covered-msi`. A score threshold lets CI accept equivalent mutants.

### Fix

```bash
clojure -M:test:mutate TARGET -t TEST --min-score 90 --min-covered-score 95
```

Exit 1 only when a score is below its threshold.

### Notes

Only useful once the runner runs in CI.

### Origin

Moved from cljs-patrol CP-0056, where the runner started.

<!-- SECTION:DESCRIPTION:END -->
