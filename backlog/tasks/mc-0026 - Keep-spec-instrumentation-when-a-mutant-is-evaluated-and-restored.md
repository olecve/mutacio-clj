---
id: MC-0026
title: "Keep spec instrumentation when a mutant is evaluated and restored"
status: Done
labels: ["run", "bug"]
priority: high
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/6
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Evaluating a mutant, and evaluating the original back, replaces the var root. A function that a test instrumented with
`clojure.spec.test.alpha/instrument` loses its instrumentation.

### Failure scenario

Target:

```clojure
(ns repro.target)
(defn f [x] (inc x))
```

Test:

```clojure
(ns repro.target-test
  (:require [clojure.spec.alpha :as s]
            [clojure.spec.test.alpha :as st]
            [clojure.test :refer [deftest is]]
            [repro.target :as sut]))

(s/fdef sut/f :args (s/cat :x int?))
(st/instrument `sut/f)

(deftest rejects-invalid
  (is (thrown? clojure.lang.ExceptionInfo (sut/f :bad))))
```

The baseline passes. Both `body -> nil` and `inc -> dec` are reported killed, so the score is 100% and the run exits 0.
With the instrumentation kept, the test would pass with both mutants, so they are survivors. After the run, the original
tests fail, because the instrumentation is gone.

### Evidence

`src/mutacio/run.clj:269` and `src/mutacio/run.clj:281`: the mutant and the original are each evaluated with
`load-text`. Neither keeps the instrumented var root or applies the wrapper again.

### Fix

Keep the original var root and its metadata, and put them back in a `finally` after each mutant. Apply instrumentation
again around each mutant when the var was instrumented. Or find that evaluating the unchanged definition breaks its
tests, and stop with a clear message that the setup is not supported.

### Notes

Severity: high. Codex reproduced it in memory. Found by the full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
