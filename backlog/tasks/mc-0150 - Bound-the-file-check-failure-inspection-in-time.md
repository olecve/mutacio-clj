---
id: MC-0150
title: "Bound the file check failure inspection in time"
status: Next
labels: ["run", "guard", "bug"]
priority: high
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/81"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When the file guard throws after a mutant ran, `run-batch` in `src/mutacio/run.clj` walks the exception's cause chain
and reads its message before it calls `:on-forget` and stops. Both call code the run does not control:

- `Throwable.getCause()` is synchronized. A stuck test that holds the monitor of the exception it threw makes the walk
  wait forever.
- An exception whose `getMessage` blocks makes the description wait forever.

The run then never drops the mutant's outcome and ends with no report.

### Evidence

The second astra review of PR 81 reproduced both: a `RuntimeException` whose monitor a stuck thread holds, and an
exception whose `getMessage` waits on a latch. Before PR 81 the run finished in both cases.

### Fix

Bound the time spent on the cause walk and the message, for example on a daemon thread with a short limit. When the
limit passes, fall back to the file check stop with the class name, and keep a cancellation or interrupt already found.

### Acceptance checks

- [ ] A test: a stuck thread holds the exception's monitor, and the run still stops with `:file-check-failed` and calls
      `:on-forget` once, within a few seconds.
- [ ] A test: `getMessage` blocks, and the run still stops with the class name.

### Origin

The second astra review of PR 81, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
