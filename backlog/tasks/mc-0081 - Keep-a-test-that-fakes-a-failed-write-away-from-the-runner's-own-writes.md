---
id: MC-0081
title: "Keep a test that fakes a failed write away from the runner's own writes"
status: Idea
labels: ["test"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When the runner checked its own code, a run printed "Warning: the cache … could not be written, so the run goes on
without it: disk full", with 225 GB free (MC-0071, 2026-12-04). A test in `apply_test` replaces `apply/write-whole` with
`with-redefs` to throw "disk full". `with-redefs` changes the var's root, so every thread sees it, and the cache writes
with `apply/write-whole` too.

In that run, a mutant in `run-cli` made a test start a whole run of `src` inside the runner, so `apply_test` ran at the
same time as the outer runner's cache write. The first commit of PR 29 stops that case. The race is still there whenever
a test runs while the runner writes, such as the thread of a stuck mutant. The run goes on without the cache, so the
outcomes are right, but the next run cannot reuse them.

### Fix

- Find the tests that `with-redefs` a function that the runner itself also calls, such as `apply/write-whole`.
- Make the fake reach only the test's own call: pass the writer in, or check the file the call writes.
- A regression test: a run of the runner on `apply` keeps its cache.

<!-- SECTION:DESCRIPTION:END -->
