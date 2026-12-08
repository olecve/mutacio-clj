---
id: MC-0089
title: "Tidy the spec registry and loaded libs in our tests"
status: Idea
labels: ["test"]
created_date: "2026-12-08"
updated_date: "2026-12-08"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A check of the runner's own tests for isolation (2026-12-08: a reading of every test, and a run in a random order with
seed 42, 523 tests, all passed) found three places where a test leaves state behind. None fails today.

1. **The spec registry.** Each `s/fdef` that a test project loads stays registered after its namespace is removed, such
   as `mutacio.fixtures.target/label`. A later test project that instruments the same name without its own `fdef`, or
   the call `(stest/instrument)` with no arguments in `run_test.clj` while a target is loaded, would use another test's
   spec.
2. **An unstrument outside `finally`.** `recording-keeps-the-spec-wrapper-that-a-value-stored` in `run_test.clj` calls
   `unstrument` in the middle of the test. A failed assertion before it leaves the var instrumented.
3. **Loaded libs.** `remove-ns` does not take a fixture namespace out of `*loaded-libs*`. A test that calls `run-cli`
   with a fixture target it did not load itself would get "No namespace" instead of a load from the classpath.

### Fix

- Remove the `fdef` entries of a test project when its namespaces are removed, in `fixtures/with-target` and
  `with-namespaces`, or give each project's `fdef` names of its own.
- Move the `unstrument` into `finally`.
- Take a removed fixture namespace out of `*loaded-libs*` in the same fixtures.

<!-- SECTION:DESCRIPTION:END -->
