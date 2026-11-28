---
id: MC-0030
title: "Read a reader-conditional parameter vector"
status: Idea
labels: ["operators", "bug"]
priority: low
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`parameter-vector?` knows a plain vector and one under metadata, but not a vector inside `#?(…)`. A function whose
parameters are written that way gets no body mutant.

### Failure scenario

In `target.cljc`:

```clojure
(defn f #?(:clj [x] :cljs [x]) x)
```

```clojure
(deftest ignores-result
  (sut/f :value)
  (is true))
```

The run gives zero mutants, lists `f` as not mutated, and exits 0. The same function with a plain `[x]` gives a
surviving body mutant.

### Evidence

`src/mutacio/forms.clj:59` (`parameter-vector?`) and `src/mutacio/forms.clj:245`.

### Fix

Read the branch of a reader conditional that Clojure reads when finding parameter vectors and arities.

### Notes

Severity: low. Codex reproduced it in memory. Found by the full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
