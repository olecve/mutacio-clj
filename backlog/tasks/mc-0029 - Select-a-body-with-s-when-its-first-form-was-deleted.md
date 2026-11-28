---
id: MC-0029
title: "Select a body with -s when its first form was deleted"
status: Idea
labels: ["cli", "bug"]
priority: medium
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A hunk that only deletes lines marks the line before it as changed. A mutant is selected only when that line is inside
the mutant's span. So when the deleted line was the first form of a body, no mutant of that body is selected.

### Failure scenario

Before:

```clojure
(defn f [x]
  (identity x)
  x)
```

After: the `(identity x)` line is deleted.

```clojure
(deftest exercises-f
  (sut/f :value)
  (is true))
```

The deletion marks the `(defn f [x]` line. The body now starts on the next line. The definition is in scope, but no
mutant is selected, so `-s` exits 0 where a full run finds a surviving body mutant.

### Evidence

`src/mutacio/git.clj:20` marks the line before a deletion. `src/mutacio/forms.clj:440` selects a mutant only when a
changed line is inside its span.

### Fix

Keep deletion points apart from changed lines. Select a body mutant when a deletion touches the start of the body. Keep
token mutants limited to the lines that changed.

### Notes

Severity: medium. Codex reproduced it in memory. Found by the full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
