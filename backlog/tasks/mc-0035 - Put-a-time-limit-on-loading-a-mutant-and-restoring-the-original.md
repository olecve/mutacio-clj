---
id: MC-0035
title: "Put a time limit on loading a mutant and restoring the original"
status: Idea
labels: ["run", "bug"]
priority: medium
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Loading a mutant and evaluating the original back run on the runner's own thread. Only the tests have a timeout, so a
mutant that loops while it loads hangs the run.

### Failure scenario

```clojure
(def value
  (loop [n 0]
    (if (< n 1)
      (recur (inc n))
      n)))
```

```clojure
(deftest computes-value
  (is (= 1 sut/value)))
```

`inc -> dec` loops while the definition is evaluated. `--timeout 100` does not help, because the timeout covers only the
tests.

### Evidence

`src/mutacio/run.clj:269` and `src/mutacio/run.clj:281` evaluate on the calling thread with no limit.

### Fix

Load and restore on a thread with a time limit. When it does not end, stop the run with exit 2 and name the mutant.

### Notes

Severity: medium. Codex reproduced it with a controlled version: it stayed in loading after 700 ms with a 10 ms test
timeout. Found by the full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
