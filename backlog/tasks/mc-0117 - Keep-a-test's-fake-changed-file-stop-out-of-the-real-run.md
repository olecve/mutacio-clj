---
id: MC-0117
title: "Keep a test's fake changed-file stop out of the real run"
status: Done
labels: ["tests", "ci"]
priority: high
dependencies: []
created_date: "2026-12-18"
updated_date: "2026-12-18"
references:
  ["https://github.com/olecve/mutacio-clj/actions/runs/50311274957", "https://github.com/olecve/mutacio-clj/pull/70"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The nightly run 50311274957 of 2026-12-18 stopped `mutacio.main` at 340 of 451 mutants:

```text
Stopped early: changed ["changed.txt"] The cache has no outcome of this mutant, so the next run runs it again.
```

`changed.txt` is a name from `main_test`: tests fake a changed file with it, such as with
`(with-redefs [guard/look (constantly ["changed.txt"])] ...)`. A mutant let such a test's stop reach the real run. The
log does not name the mutant: it stopped after the definition at line 340 of the progress, and 111 mutants did not run.

### Cause

The nightly runs of 2026-12-18, 19 and 20 all stopped this way, at the same point. The trace of 2026-12-20 shows the
last step: the mutant `resume-target/1255:10/if->if-not`, stuck, timed out at 2.9 s.

1. The mutant flips the `if` of the loop in `resume-target`, so the loop starts a new JVM when it should stop.
2. `a-child-file-change-stop-still-checks-the-command-guard` in `main_test` replaces `guard/look`,
   `run/files-changed-stop` and `mutate/mutate-in-child` with `with-redefs`. Its fake `mutate-in-child` always returns a
   stop, so the mutated loop calls it forever.
3. The test times out, and the runner counts the mutant as stuck. The test's thread still loops inside `with-redefs`, so
   the fakes stay in place for the whole JVM.
4. Before the next JVM starts, the runner checks its own guard in `handoff-stop`. It calls the fake `guard/look`, which
   returns `["changed.txt"]`, and the fake `run/files-changed-stop`, whose text `changed ["changed.txt"]` is the stop.
   No file changed.

The problem is general: a test that replaces a var the runner itself uses can break the runner when a mutant makes the
test hang.

### Fix

- `resume-target` and `handoff-stop` take the guard's `look` and `files-changed-stop` from `::handoff-functions` in
  their options, as they already take `forget!`, `mutate-in-child` and `handoff-stop`.
- The tests of `resume-target` pass their fakes there, not with `with-redefs`.
- The command puts the real `guard/look` and `run/files-changed-stop` into `::handoff-functions` when it starts.
- Regression tests: `a-handoff-checks-the-guard-of-its-options-not-the-var` leaves fakes on the vars, as a stuck test
  would, and checks that `handoff-stop` uses the functions of its options.
  `every-handoff-gets-the-real-guard-functions-from-the-command` checks that each handoff of a command gets the real
  functions.

### Acceptance checks

- [x] The mutant is named.
- [ ] A regression test fails without the fix.
- [ ] A nightly run checks all mutants of `mutacio.main` with no early stop.

### Origin

The first parallel nightly, 2026-12-18.

<!-- SECTION:DESCRIPTION:END -->
