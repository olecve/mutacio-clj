---
id: MC-0056
title: "Report first to last on a one-item sequence apart"
status: Idea
labels: ["report", "operators"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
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

### Fix

Choose after a look at the counts of MC-0004:

- Report a surviving `first -> last` apart from the other survivors, as "possibly harmless", with the reason to check.
- Find the clear cases, such as `first` of a `filter` on `identical?` or `=` to one value, and leave them out.
- Let one setting turn an operator off for a definition or a namespace.

### Origin

Feedback from a week of runs of v0.1.3 on a consumer project, 2026-12-03: about 15 runs, one of 265 mutants with 6
survivors, all harmless.

<!-- SECTION:DESCRIPTION:END -->
