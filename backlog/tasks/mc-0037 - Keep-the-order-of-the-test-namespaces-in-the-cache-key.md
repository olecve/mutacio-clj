---
id: MC-0037
title: "Keep the order of the test namespaces in the cache key"
status: Done
labels: ["cache", "bug"]
priority: medium
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/9
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The cache key sorts the `-t` namespaces, but the run uses them in the given order. When the order changes an outcome, a
cached run reuses an outcome that a new run would not give.

### Failure scenario

Target:

```clojure
(def mode (atom false))
(defn f [] (if @mode true true))
```

Three test namespaces:

```clojure
;; repro.reset-test
(deftest reset-state (reset! sut/mode false))

;; repro.setter-test
(deftest set-state (reset! sut/mode true))

;; repro.checker-test
(deftest check-state (is (true? (sut/f))))
```

With `-a`, both orders pass the baseline. For the first `true -> false` mutant, the order reset, setter, checker kills
it, and reset, checker, setter lets it survive. The two runs have the same cache key, so the second can reuse the first
one's outcome without running a test.

### Evidence

`src/mutacio/cache.clj:175` sorts the namespaces in `run-key`. `src/mutacio/run.clj:76` runs them in the given order.

### Fix

Keep the given order in the key, or run the namespaces in sorted order everywhere. A run with no `-t` (MC-0025) already
sorts them.

### Notes

Severity: medium. Codex reproduced it: the outcomes differ and the keys are the same. Found by the full code review of
2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
