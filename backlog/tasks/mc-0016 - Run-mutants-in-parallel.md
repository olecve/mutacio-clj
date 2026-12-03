---
id: MC-0016
title: "Run mutants in parallel"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0063", "MC-0058"]
created_date: "2026-11-28"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner runs one mutant at a time in one JVM.

### Why

mutator and clj-mutate run mutants in parallel, each worker on its own copy of the files.

### Fix

`--jobs N`, as [ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md) decides: the main JVM feeds N
long-lived worker JVMs with batches of definitions, the most costly first, and the workers take the next batch when they
are free. Evaluating forms in parallel in one JVM is not safe.

Before it can be on:

- The file guard checks the whole working directory, so a file that a test of one child writes stops another child.
- The tests of two children can use the same port, database or temporary file.
- The output of each worker goes to `.mutate-cache/workers/N.log`, and only its last lines show when it fails, as ADR
  0011 says. The progress shows a line for each definition when its batch ends.

### Notes

A CI runner with few cores gains little. Measure first.

A target is a bad unit of work for N JVMs. On 2026-12-03, on commit `6ccafe0`, one JVM ran `apply`, `error`, `parser`,
`progress` and `report` with `--fresh` in 717 s, and the 91 mutants of `report` took 331 s of it. With one target for
each child, the other children wait for `report`. Give the work in batches of definitions instead, the most costly batch
first, with the cost from the tests that each plan runs and their times. One baseline for all children (MC-0054) gives
those plans and times.

The same measurement showed no slowdown of one long JVM: the mutants of `report` took 331 s after the four other
targets, and 348 s alone in a new JVM. So the children need no replacement after a set amount of work. A new JVM gave 3
timeouts in `print-report` where one JVM killed the mutants, so the outcomes of the modes can differ through timeouts.
Two runs of the same mode took 865 s and 717 s, so compare times only on runs close together, on a cool machine.

<!-- SECTION:DESCRIPTION:END -->
