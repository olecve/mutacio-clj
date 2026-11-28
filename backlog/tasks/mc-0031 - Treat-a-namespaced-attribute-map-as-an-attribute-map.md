---
id: MC-0031
title: "Treat a namespaced attribute map as an attribute map"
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

An attribute map is recognized only by the zipper tag `:map`. A namespaced map has the tag `:namespaced-map`, so its
values get mutants, and a `:mutate/skip` written in it is not read.

### Failure scenario

```clojure
(defn f #:info{:a true} [] :ok)
```

```clojure
(deftest returns-ok
  (is (= :ok (sut/f))))
```

The run makes a `true -> false` mutant inside the attribute map, reports it as a survivor and exits 1, though the
reference says attribute maps are not mutated. `(defn f #:mutate{:skip "intentional"} [] true)` runs its mutants instead
of skipping them.

### Evidence

`src/mutacio/forms.clj:66` and `src/mutacio/forms.clj:216` check for the tag `:map` only.

### Fix

Recognize `:namespaced-map` wherever map structure matters, and read its expanded keys for skip metadata.

### Notes

Severity: low. Codex reproduced it in memory. Found by the full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
