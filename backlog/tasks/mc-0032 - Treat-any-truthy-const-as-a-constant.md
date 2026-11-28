---
id: MC-0032
title: "Treat any truthy :const as a constant"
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

A def counts as a constant only when its `:const` is `true`. Clojure treats any truthy value as const, so a def with
`^{:const :yes}` gets mutants that cannot take effect.

### Failure scenario

```clojure
(def ^{:const :yes} enabled true)
(defn enabled? [] enabled)
```

```clojure
(deftest enabled-by-default
  (is (true? (sut/enabled?))))
```

Changing `enabled` to `false` leaves the compiled caller returning `true`, so the runner reports a survivor that no test
can catch.

### Evidence

`src/mutacio/forms.clj:174`: `(true? (:const (meta …)))`.

### Fix

Check `:const` for truthiness, as the compiler does.

### Notes

Severity: low. Codex reproduced it in memory. The `true?` check was confirmed in the code. Found by the full code review
of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
