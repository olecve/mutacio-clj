---
id: MC-0156
title: "Run property tests with a fixed seed and a set run count"
status: Idea
labels: ["feature", "test-selection", "cache"]
priority: medium
dependencies: []
created_date: "2026-12-28"
updated_date: "2026-12-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A property test from `org.clojure/test.check`, written with `defspec`, draws new random inputs on each run. In a
mutation run this gives two problems:

- A mutant can be killed in one run and survive the next. Cached outcomes and `--iterate` then flip from run to run.
- The baseline records which tests call each function. With random inputs, that set can change between the baseline and
  a mutant's run, so test selection can leave out a test that would have killed the mutant.

A `defspec` with 100 or more runs is also much slower than a `deftest`, and every mutant that selects it runs it again.

### Fix

- Fix the seed for the whole run, for example through `clojure.test.check.clojure-test/*default-opts*`, and print it.
- Add a flag that sets the run count of each `defspec` during a mutation run, such as through `*default-test-count*`.
- Put the seed and the run count in the cache key, so a cached outcome is reused only with the same values.
- Find out what a `defspec` that sets its own seed or run count in its options does, and document it.

### Acceptance checks

- [ ] A test project with a `defspec`: two runs with the same seed give the same outcomes, and the baseline's test
      selection matches the mutants' runs.
- [ ] A test: the run-count flag reaches the `defspec`.
- [ ] A test: a different seed or run count does not reuse a cached outcome.

### Origin

An idea from a project that uses mutacio and plans property tests, 2026-12-28.

<!-- SECTION:DESCRIPTION:END -->
