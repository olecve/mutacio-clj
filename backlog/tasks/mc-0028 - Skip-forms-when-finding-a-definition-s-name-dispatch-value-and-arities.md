---
id: MC-0028
title: "Skip #_ forms when finding a definition's name, dispatch value and arities"
status: Done
labels: ["operators", "bug"]
priority: medium
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/7
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The helpers that find a definition's name and a `defmethod`'s dispatch value count child forms by position, and a `#_`
form counts as one. So a name or a dispatch value can get a mutant, which the restore cannot undo.

### Failure scenario

```clojure
(defmulti route identity)
(defmethod route #_old-dispatch true [_] :yes)
```

```clojure
(deftest routes-true
  (is (= :yes (sut/route true))))
```

The runner makes a `true -> false` mutant of the dispatch value. It adds a method for `false`, then restores only the
method for `true`, so the method table keeps both. The same happens for `(defn #_ignored first [xs] xs)`: it makes a
`first -> last` mutant of the name, leaves `last` interned, and names the definition `defn@1`.

### Evidence

`src/mutacio/forms.clj:81` (`declared-name?`) and `src/mutacio/forms.clj:89` (`dispatch-value?`) use `z/right`.
`src/mutacio/parser.clj:16` (`declared-name-loc`) does too. `written-child-locs` drops `:uneval` nodes, but these
helpers do not use it.

### Fix

Use one list of the children the reader sees (`written-child-locs`) for heads, names, dispatch values and arities.

### Notes

Severity: medium. Codex reproduced it in memory. The positional `z/right` steps were checked in the code. Found by the
full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
