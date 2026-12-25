---
id: MC-0136
title: "Stop safely when the file guard fails after a stuck test"
status: Done
labels: ["run", "guard", "bug"]
priority: medium
dependencies: []
created_date: "2026-12-23"
updated_date: "2026-12-25"
references: ["https://github.com/olecve/mutacio-clj/pull/76", "https://github.com/olecve/mutacio-clj/pull/81"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A test that still runs after its timeout can keep a `with-redefs` active while `run-batch` in `src/mutacio/run.clj`
looks for changed files. PR 76 makes `run-batch` take `guard/look` and `files-changed-stop` before the first mutant
runs, but the guard calls more vars: its git lookup calls `clojure.java.shell/sh` through the var in
`src/mutacio/git.clj` (about line 28). If the stuck test redefined `shell/sh` to throw, `guard/look` throws. The
exception leaves `run-batch` before `:on-forget` runs, so the cache keeps an outcome of the mutant, and the run ends
with no report. With `--jvm-per-target`, a child that ends with no report can let the next target run on changed files.

Taking each var before the run does not end this: any var the guard reaches can be replaced. A stuck mutant has had this
since the guard came. PR 76 adds a stuck later check as one more way to reach it.

### Evidence

The fourth astra review of PR 76 reproduced it in memory: a later check stuck inside a `with-redefs` of `shell/sh` that
throws. On `main` the run stopped with `:plan-stuck` and called `:on-forget` once. On the branch it threw and called
`:on-forget` zero times.

### Fix

Catch a failure of the guard after a mutant ran. Call `:on-forget` for the mutant first, and stop the run with a clear
reason that says the file check failed, so no later mutant or target runs on files that may have changed.

### Acceptance checks

- [x] A test: a stuck check holds a `with-redefs` of `shell/sh` that throws, and the run stops with a reason, calls
      `:on-forget` once, and runs no later mutant.

### Origin

The fourth astra review of PR 76, 2026-12-23.

<!-- SECTION:DESCRIPTION:END -->
