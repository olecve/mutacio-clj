---
id: MC-0090
title: "Run our tests in a random order in CI"
status: Idea
labels: ["ci", "test"]
created_date: "2026-12-08"
updated_date: "2026-12-08"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner assumes that each `deftest` is isolated (ADR 0017, `CLAUDE.md`): a test does not rely on state that another
test changed. Our own suite passed a run in a random order on 2026-12-08, but nothing checks that a later change keeps
it so. A test that depends on another test shows only when the order changes.

### Fix

- A CI job that runs the suite with the test namespaces and the tests in each namespace in a random order, keeping each
  namespace's `:once` fixtures, with a new seed each run.
- The job prints the seed, so a failure can be run again with the same order.
- A failure fails the job. The log names the seed and the failing tests.
- Run it on each pull request, next to the usual run in name order, or each night if it takes too long.

### Notes

The script of the isolation check shuffled namespaces and test vars with `java.util.Random` and ran each namespace with
`clojure.test/test-vars`. Users may want the same for their suites: consider a `--shuffle` option of the runner later.

<!-- SECTION:DESCRIPTION:END -->
