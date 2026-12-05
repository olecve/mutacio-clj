---
id: MC-0056
title: "Report first to last on a one-item sequence apart"
status: Idea
labels: ["report", "operators"]
created_date: "2026-12-03"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`first -> last` survives when the sequence can hold only one item, and the mutant is then harmless. It is the most
common harmless survivor in a consumer project: 4 in one pull request, and more in earlier ones. Each time, a person
writes the same reason or adds `; mutate: skip first: …`. Shapes:

```clojure
(first (filter #(identical? (z/node %) node) children)) ; an identity filter matches at most once
(first (project root))                                  ; the projection of one root gives one node
```

Our own code has the same case: `forms/namespace-skip` has a skip marker on `first` of the attribute map (MC-0055).

A second shape, from a run of v0.1.5 on a consumer project (2026-12-04): 4 of 6 survivors came after an equality guard.
Once `(apply = xs)` holds, every item of `xs` is the same, so `first` and `last`, and `every?` and `some` on the items,
give the same result:

```clojure
(if (apply = xs) (first xs) fallback)            ; first -> last survives
(when (apply = ks) (every? pred (keep m ks)))    ; every? -> some survives
```

### Fix

Choose after a look at the counts of MC-0004:

- Report a surviving `first -> last` apart from the other survivors, as "possibly harmless", with the reason to check.
- Find the clear cases, such as `first` of a `filter` on `identical?` or `=` to one value, and leave them out.
- Let one setting turn an operator off for a definition or a namespace.
- Check each guard case before leaving it out. `every? -> some` is the same only when the collection is not empty: with
  `(keep m ks)` empty, `every?` gives `true` and `some` gives `nil`. In the reported case an outer
  `(if-let [defined (seq (keep m ks))] …)` rules that out, so the shape is `(apply = ks)` plus a `seq` guard on the same
  collection.
- For the equality guard: leave out `first -> last` and `every? -> some` on a collection that the same form tests with
  `(apply = coll)`, or show them with the hint "likely the same: guarded by `(apply = coll)`".

### Origin

Feedback from a week of runs of v0.1.3 on a consumer project, 2026-12-03: about 15 runs, one of 265 mutants with 6
survivors, all harmless.

<!-- SECTION:DESCRIPTION:END -->
