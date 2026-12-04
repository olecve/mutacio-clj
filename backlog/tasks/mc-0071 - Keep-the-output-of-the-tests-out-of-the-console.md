---
id: MC-0071
title: "Keep the output of the tests out of the console"
status: Review
labels: ["run", "report"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`run/run-tests` keeps what the tests write to `*out*`, but not what they write to `*err*` or `System.err`. A project
whose tests print progress to the error stream fills the console each time a mutant runs its tests: one run of a
consumer project gave about 8,600 lines, nearly all of them test output, and the lines of the runner and the survivors
were lost in them.

### Fix

- Keep the error output of each test run too, as the standard output is kept now, and show it only when the baseline
  fails.
- `--show-test-output` prints the output of the tests as they run, for a reader who needs it.
- Look at `System.err` written by other threads: binding `*err*` does not catch it, and replacing `System.err` changes
  it for the whole JVM.

### Origin

Feedback from a run of v0.1.4 with 8 targets on a consumer project, 2026-12-04.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- `run/run-tests` keeps `*out*`, `*err*`, `System.out` and `System.err` in one UTF-8 buffer, also what threads the tests
  start write to the process streams. It puts back the process streams in `finally`, also after a timeout.
- The kept output shows where it showed before: when the baseline fails, and the first 20 lines in the note of a failed
  recording.
- `--show-test-output` leaves `*out*`, `*err*` and the process streams on the console. `run-cli` binds it for the run,
  child JVMs of `--jvm-per-target` get it, and `--apply` and `--restore` refuse it.
- A test project, `test-output`, prints through every channel and from a thread. Tests check the console text of real
  `run-cli` runs.
- The usage, the reference and the guide describe it, with the limit: a logger that stored a process stream when it
  started still prints to the console.
- Four tests of the warning about left-out test namespaces now limit where the run looks for namespaces. A mutant in
  `run-cli` made them mutate the runner's own `src` from inside its tests.

## Verification

- `clojure -M:test` passes. cljfmt, clj-kondo (no warnings) and Prettier pass.
- The 9 new tests fail on the source of main.
- Mutation check of the changed definitions of `mutacio.main` with only `mutacio.main-test`: 47 mutants, 47 killed.
  `usage` has no operator that applies. The capture is in `run`, which has `:mutate/skip`.
