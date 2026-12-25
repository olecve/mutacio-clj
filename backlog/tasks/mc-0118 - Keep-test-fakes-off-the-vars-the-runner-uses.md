---
id: MC-0118
title: "Keep test fakes off the vars the runner uses"
status: Idea
labels: ["tests", "ci"]
dependencies: ["MC-0117"]
created_date: "2026-12-21"
updated_date: "2026-12-25"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

MC-0117 found that a test which replaces a var with `with-redefs` can break the runner when it checks its own code: a
mutant makes the test hang, the test times out, its thread stays inside `with-redefs`, and the fake stays in place for
the whole JVM. The runner then calls the fake. MC-0117 fixed the one case the nightly showed, the guard check of a
handoff.

`test/mutacio/main_test.clj` has about 90 more `with-redefs` of vars in `mutacio.main`, `mutacio.run`, `mutacio.cache`,
`mutacio.lock` and `mutacio.apply` that the runner also calls, such as `run/run-tests`, `cache/write-baseline!`,
`lock/project-folder` and `mutate/this-jvm`. No nightly has shown one of them leak yet.

The review of PR 83 found one more kind: core functions. The bounded failure inspection in `run-batch` calls
`clojure.core/swap!` on its state after the wait. A stuck test that leaves a `with-redefs` of `swap!` in place can make
the run skip `:on-forget`, lose an interrupt, or wait forever. A test that fakes a core function is unlikely, so this is
recorded here, not fixed. If it is fixed, call the atom's Java `.swap` method, or take the function before the first
mutant runs.

The review of the MC-0145 change found one more. `run/checked-look` takes the thread constructor and the wait before the
first mutant, but it still calls `inspect-file-check-failure`, `file-check-cancellation` and the description helper
through their vars. A stuck test that fakes one of them can skip the drop of the outcome or swallow an interrupt. Only a
test that fakes a private function of `run.clj` can do this, and the runner does not mutate `run.clj`. If it is fixed,
build the whole inspection as one closure when the check is taken.

### Fix

Build it only when a nightly stops or fails in a way that a leaked fake explains. Then move that fake into the options,
as MC-0117 did with `::handoff-functions`, or capture the real function when the command starts.

### Acceptance checks

- [ ] The leak is named from a nightly trace.
- [ ] A regression test fails without the fix.

### Origin

The static list of `with-redefs` that Codex made for MC-0117, 2026-12-21.

<!-- SECTION:DESCRIPTION:END -->
