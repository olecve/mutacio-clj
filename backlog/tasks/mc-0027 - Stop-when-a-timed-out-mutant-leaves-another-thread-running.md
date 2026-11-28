---
id: MC-0027
title: "Stop when a timed-out mutant leaves another thread running"
status: Done
labels: ["run", "bug"]
priority: high
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/2
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

On a timeout, the runner interrupts the test thread and checks only that thread. A `future` or another worker thread
that a test started can keep running the mutated code.

### Failure scenario

Target:

```clojure
(defn value []
  (loop [n 0]
    (if (< n 1)
      (recur (inc n))
      n)))
```

Test:

```clojure
(deftest computes-value
  (is (= 1 @(future (sut/value)))))
```

The `inc -> dec` mutant loops in the future's thread. The interrupt ends the deref in the test thread, so `stuck?` is
false. The outcome is `{:outcome :timeout, :stuck? false}`, with no stop, while the future still runs. The run goes on
with a thread that changes shared state, and caches the outcome as a timeout that can be reused. The reference says that
a run stops when a mutant's tests keep running.

### Evidence

`src/mutacio/run.clj:81` runs the tests on one thread, and `src/mutacio/run.clj:174` (`stuck?`) checks only that thread.

### Fix

Count the threads that are alive before the tests, and compare after a timeout. When a new thread still runs after the
grace time, stop as for a stuck test thread. A worker JVM (MC-0010) would contain it fully.

### Notes

Severity: high. Codex reproduced it in memory. Found by the full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
