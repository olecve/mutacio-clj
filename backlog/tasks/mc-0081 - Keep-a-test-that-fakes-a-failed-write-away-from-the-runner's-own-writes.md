---
id: MC-0081
title: "Keep a test that fakes a failed write away from the runner's own writes"
status: Done
labels: ["test"]
created_date: "2026-12-04"
updated_date: "2026-12-08"
references:
  - https://github.com/olecve/mutacio-clj/pull/45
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

The nightly run on 2026-12-08 found the same problem in the handoff after a stuck mutant (ADR 0016). A mutant in
`mutacio.main` left a test thread looping inside `with-redefs` of `mutate-in-child`. The stub returned
`{:stopped "plan" :stop-reason :plan-stuck :stuck-mutant "plan-id"}`. The command's JVM then called that stub to hand
off the rest of the target and to run later targets. Each got the fake stuck-plan summary, and the command exited 2.
Only a run of mutacio on itself reaches this case: a user's tests do not stub mutacio's functions.

### Fix

- Capture the handoff functions before the run loads or runs tests. Pass them through the handoff options so the stuck
  thread cannot replace the calls of the command's JVM.
- Capture `apply/write-whole` when a cache store opens. Use that writer for outcomes, the final summary and removals.
  The handoff captures the writer and `cache/forget!` too, for a file-change stop.
- Keep direct calls of `resume-target`, `mutate-in-child` and `mutate-in-children` testable with `with-redefs`. They use
  the vars when no captured functions were passed in.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

`mutate` captures function values once per run, before tests start, rather than at namespace load time. Test selection
can still observe calls, and unit tests can install their stubs before entering the runner. Cache stores keep their
writer in memory; no functions go into the cache file. The cache-removal callback also keeps the function from before
tests run. No new phase, JVM or retry is added, so the existing timings cover the work.

Both reported cases are covered. There is no remaining work in MC-0081. This change protects these calls; general
isolation of the runner from the code it tests remains the worker-JVM work of ADR 0013. User options and report formats
stay the same, so `docs/reference.md` needs no change.

## Verification

- A separate-process regression leaves a stuck test inside `with-redefs` of the handoff functions, `cache/forget!` and a
  writer that throws "disk full". The real child JVMs finish the target and the later target, and retain every outcome
  in the cache. A later mutant prints its JVM id, which differs from the command's JVM.
- A separate file-change scenario checks that the handoff removes the stuck mutant from the cache despite the live
  stubs, retains the other outcome and stops before the later target.
- Isolated cache tests check outcome writes, final-summary writes and removals after the writer's var is replaced.
- All five new tests fail against `main` (`6b0bffe24a65450be2338a7041632111db575e70`), with 21 assertion failures and no
  errors. Its two production files were loaded from a temporary directory, with no branch change. The nightly regression
  exits 2, gives both targets the fake stuck-plan summary and prints the fake "disk full" warning.
- `clojure -M:test`: 559 tests, 2,242 assertions, no failures or errors. `cljfmt check src test test-projects` passes.
  `clj-kondo --lint src test test-projects` reports zero errors and warnings. Prettier 3.9.9 passes for every Markdown
  file. No local mutation check was run.
