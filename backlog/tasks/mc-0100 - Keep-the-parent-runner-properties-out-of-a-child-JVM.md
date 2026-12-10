---
id: MC-0100
title: "Keep the parent's runner properties out of a child JVM"
status: Done
labels: ["run", "bug"]
priority: high
created_date: "2026-12-10"
updated_date: "2026-12-10"
references:
  ["https://github.com/olecve/mutacio-clj/actions/runs/48554330065", "https://github.com/olecve/mutacio-clj/pull/48"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The nightly run of 2026-12-10 (run 48554330065, on `main` after PR 47) stopped early for `mutacio.parser`,
`mutacio.progress` and `mutacio.report`: "The tests fail before any mutation". The failing test was
`run-child-passes-baseline-targets-only-when-present`.

After the stuck mutants of `mutacio.main`, the later targets run in new JVMs that get `-Dmutacio.baseline-targets=[…]`.
A child JVM copies the JVM options of its parent through `this-jvm` and `jvm-options`, so it copies that property too.
In such a JVM, `run-child` with no baseline targets still passes the parent's value. The test saw it and failed, so the
baseline failed.

The same copy can reach a real child: a JVM started from a child holds the old `mutacio.*` properties next to the new
ones.

### Fix

`jvm-options` leaves out every `-Dmutacio.*` option. `run-child` sets the runner's properties for each child.

### Verification

- New test `jvm-options-leave-out-the-runner-properties` fails without the fix and passes with it.
- `clojure -J-Dmutacio.baseline-targets='[a]' -M:test -v mutacio.main-test/run-child-passes-baseline-targets-only-when-present`
  fails with 2 failures without the fix, as in the nightly run, and passes with it.
- 612 tests, cljfmt, clj-kondo and prettier pass.

<!-- SECTION:DESCRIPTION:END -->
