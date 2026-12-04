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

- `run/run-tests` keeps `*out*`, `*err*`, `clojure.test` output and both process streams in one UTF-8 buffer, also what
  threads the tests start write to the process streams.
- The first capture replaces `System.out` and `System.err` once with forwarding streams. They write to the last capture
  still open, or to the console when none is. A capture only opens and closes its entry, so nested runs can end in any
  order: an earlier design that swapped and restored the streams for each run sent output to a closed buffer when an
  outer run timed out before its inner run.
- `run/with-process-streams` opens a capture for a call. `run-tests` and the test helper `fixtures/capture-console` use
  it, so a test that watches the console also works inside an outer run, as when the runner checks its own code.
- Console output is decoded from UTF-8 and printed in the console's charset; a character split across two writes waits
  for the rest.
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
- Mutation check of the changed definitions of `mutacio.main` with only `mutacio.main-test`: no survivors. The capture
  code is in `run`, which has `:mutate/skip`.
