---
id: MC-0010
title: "Run a mutant's tests in a worker JVM that can be stopped after a hang"
status: Done
labels: ["run"]
created_date: "2026-11-28"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The original task combined continuation after a stuck mutant with worker isolation. Continuation is implemented. The
remaining isolation cases belong to the worker supervisor.

### Fix

Close this task as absorbed, not as proof that the full worker guarantee is implemented.

- [ADR 0016](../../docs/adr/0016-keep-a-run-going-after-a-stuck-mutant.md) and
  [MC-0084](mc-0084%20-%20Keep-the-run-going-after-a-stuck-mutant.md) implement continuation in replacement JVMs.
- MC-0053 provides per-target children. MC-0062 will provide normal worker execution from the beginning.
- [MC-0063](mc-0063%20-%20Replace-a-worker-that-hangs-crashes-or-runs-out-of-memory.md) now owns the remaining
  acceptance cases: keep the command JVM clean and end escaped work in another namespace, a preexisting thread, or a
  virtual thread. Those worker cases remain open there.

### Acceptance checks

- [x] Link the implemented continuation to ADR 0016 and MC-0084.
- [x] Transfer clean-main and escaped-thread cases to MC-0063 before closing this task.
- [x] Keep normal worker isolation open in MC-0062/0063. Do not claim it exists from handoff alone.

### Changes 2026-12-11

Marked Done as absorbed by ADR 0016 / MC-0084 and the remaining worker tasks. Moved all residual isolation cases into
MC-0063. This closes a duplicate task, not unfinished worker implementation. The original reasoning and examples remain
below.

<!-- SECTION:DESCRIPTION:END -->

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

### Problem

When a mutant's tests still run after the timeout, the run stops, and the mutants after it are not reached.

### Why

Heretic runs tests in worker JVMs and replaces a worker after a hang
([runner_process.clj](https://github.com/parenstech/heretic/blob/45ed7c7deffd5fee1b3050efa7396d0113b30a4f/src/heretic/runner_process.clj)).
The run could then go on.

### Fix

Keep one warm JVM for the normal path. Start a worker only to replace a JVM that a stuck mutant disturbed, or run each
target in a worker that the main process can stop.

MC-0084 ([ADR 0016](../../docs/adr/0016-keep-a-run-going-after-a-stuck-mutant.md)) does the first part: after a stuck
mutant, the run goes on in a new JVM for the target. What is left here is a worker that the main process can stop while
the original JVM stays clean, which the worker JVMs of milestone `m-0` give.

### Notes

This changes the one-JVM decision of ADR 0001. Record it in a new ADR. MC-0053 adds a child JVM for each target, which
this can build on.

A worker would also catch the threads that MC-0027 cannot find by their stack: a thread that runs only code of another
namespace, such as a function the target passes to a `future`, and a thread that already ran the tests' or the target's
code before the tests started and then takes a new looping task, and a virtual thread, which `Thread/getAllStackTraces`
does not list.
