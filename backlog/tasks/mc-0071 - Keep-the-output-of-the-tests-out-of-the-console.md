---
id: MC-0071
title: "Keep the output of the tests out of the console"
status: Next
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
