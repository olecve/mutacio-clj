---
id: MC-0129
title: "Clean up the loaded libraries of the more stages fixture"
status: Idea
labels: ["tests"]
priority: low
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-22"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The fixture in `test/mutacio/fixtures.clj` (about lines 107 to 117) that `with-more-stages` uses removes its four
namespaces but leaves their symbols in `clojure.core/*loaded-libs*`. A later `require` of one of them then returns
without loading it, while `find-ns` gives `nil`. This breaks the rule that each deftest is isolated.

### Fix

Bind `clojure.core/*loaded-libs*` to a fresh ref with the current set while the fixture runs. The review checked that
this stops the leak and the stage tests still pass.

### Acceptance checks

- [ ] After the fixture, `(contains? @#'clojure.core/*loaded-libs* ns)` is false for each of its namespaces.

### Origin

The astra review of the MC-0120 change, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
