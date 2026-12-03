---
id: MC-0057
title: "Hint at a guard that a later check repeats"
status: Idea
labels: ["report"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A mutant of a guard survives when another check makes the guard redundant. A person must then read the code to see that
the survivor is harmless. Two shapes from a consumer project:

```clojure
(when (apply = vars)
  (every? #(get defs %) vars)) ; every? -> some survives: after (apply = vars), all items are equal
```

An index that lets in too many candidates, which a later step filters again: `false -> true` and `and -> or` inside the
first filter survive.

### Fix

Study first. A report hint for a survivor inside a filter whose output is filtered again would make the second shape
quick to dismiss. The first shape needs knowledge of values, so it may stay a skip marker. See also MC-0013, which shows
why a survivor was not caught.

### Origin

Feedback from a week of runs of v0.1.3 on a consumer project, 2026-12-03.

<!-- SECTION:DESCRIPTION:END -->
