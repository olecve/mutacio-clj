---
id: MC-0071
title: "Keep the output of the tests out of the console"
status: Done
labels: ["run", "report"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references:
  - https://github.com/olecve/mutacio-clj/pull/29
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

- `run/run-tests` keeps `*out*`, `*err*`, `clojure.test` output and both process streams in one UTF-8 buffer, also what
  threads the tests start write to the process streams.
- The first capture replaces `System.out` and `System.err` once with forwarding streams. They write to the last capture
  still open, or to the console when none is. A capture only opens and closes its entry, so nested runs can end in any
  order: an earlier design that swapped and restored the streams for each run sent output to a closed buffer when an
  outer run timed out before its inner run.
- `run/with-process-streams` opens a capture for a call. `run-tests` and the test helper `fixtures/capture-console` use
  it, so a test that watches the console also works inside an outer run, as when the runner checks its own code.
  `run/with-console` opens a scope that prints text to a console in its own charset, in the same list.
- A console scope decodes UTF-8 and keeps a character split across two writes until the rest comes. When the scope ends,
  or the stream closes, an unfinished character prints as a replacement character to its own console.
- The lock covers only choosing the scope and decoding. The write happens outside it, so a console that blocks does not
  stop a run from opening its capture. A test that prints to that console still waits, as it would without the runner.
- A process stream that other code replaces after the first capture stays in place. A logger that stored an original
  stream before the first capture still writes to the console.
- The kept output shows when the baseline fails, and its first 20 lines in the note of a failed recording.
- `--show-test-output` opens no capture and leaves `*out*` and `*err*` alone. `run-cli` binds it for the run, children
  of `--jvm-per-target` get it, and `--apply` and `--restore` refuse it.
- Four tests of the warning about left-out test namespaces now limit where the run looks for namespaces. A mutant in
  `run-cli` made them mutate the runner's own `src` from inside its tests.

## Verification

- `clojure -M:test` passes; cljfmt, clj-kondo (no warnings) and Prettier pass.
- The new tests of the first design fail on the source of main. Each review fix has a test that failed before it: wide
  `int` writes, a nested run that ends after its outer run, a test's own capture around a nested run, and that capture
  around a nested run whose outer run times out.
- Each round 4 fix has a test that fails on the commit before it: a console that blocks, an unfinished character after a
  change of console, and closing a forwarding stream.
- Mutation check of the changed definitions of `mutacio.main` with only `mutacio.main-test`: no survivors. The capture
  code is in `run`, which has `:mutate/skip`.
- A self-mutation run of `mutacio.parser` with all tests passes its baseline of 446 tests and kills 5 of 5 mutants, so
  the tests that watch the console also pass inside a run.
- Limit: when nested runs end out of order, as only happens when the runner checks its own tests, other edge cases may
  remain. They cannot reach a user's project, whose tests do not start runs.
