---
id: MC-0001
title: "Neutral check before mutating a definition"
status: Idea
labels: ["run"]
created_date: ""
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A value a def computes when the namespace loads keeps the original code, so mutants only it reaches survive falsely.

### Why

Ruby's mutant runs each subject unchanged through the same path first. Catches false survivors from the
evaluate-and-restore path.

### Fix

```clojure
;; evaluate the unchanged form, run its selected tests; if they fail, mark the definition 'not mutable' instead of reporting survivors
```

### Notes

One extra run per definition; could reuse the test-plan check from cljs-patrol PR 165.

### Order

Needs a new design before work starts. The runner already runs the selected tests once without a mutation, and replaying
unchanged code cannot show a caller that kept the original function value; ADR 0005 records that limit.

### Origin

Moved from cljs-patrol CP-0053, where the runner started.

<!-- SECTION:DESCRIPTION:END -->
