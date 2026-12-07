---
id: MC-0063
title: "Replace a worker that hangs, crashes or runs out of memory"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0062"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A worker can get stuck, hang, crash or run out of memory. With N workers, this must not stop the run or lose an outcome
([ADR 0013](../../docs/adr/0013-supervise-the-worker-jvms.md), "Failures").

### Fix

- A deadline for each phase: 5 minutes for the start and the load, the limit of the baseline or `--timeout` for the
  first run of the tests from `:baseline-started`, with a test of slow loading and fast tests, twice the timeout of the
  run plus 10 s for a plan, with a test where `--timeout` is much longer than the tests in the coverage record, and
  twice the timeout in the `:plan` message for a mutant. A test has a worker that never sends its first plan. When a
  worker misses a deadline, a thread apart from the loop writes its thread dump to the log, with `jcmd`, or `SIGQUIT`
  when there is no `jcmd`, within 10 s. Then the worker is ended, with a dump or without one.
- The end of a worker from two signals: the end of the connection and `Process.onExit`, with the exit code in the
  reason.
- `-XX:+ExitOnOutOfMemoryError` and a collection usage threshold on the heap pools in the worker, so only memory that
  stays after a collection counts. A test has a peak that a collection frees, and no `:memory-error`. The mutant gets
  `:memory-error` and does not run again.
- A crashed mutant goes back on the queue once, then gets `:crashed`. A plan that stays stuck does not run again.
- A worker that fails before `:ready` stops the run. When its first run of the tests fails, the message points to a
  port, database or file that the workers share, and to the worker number or `--jobs 1`. After that, K new workers in a
  row with no mutant done stop it.
- Tests end a worker in the middle of a batch, crash it twice on one mutant, and make a plan stay stuck.
- Keep the rules of MC-0084 and [ADR 0016](../../docs/adr/0016-keep-a-run-going-after-a-stuck-mutant.md) for a stuck
  mutant: it counts as caught, its id goes in `:restarts`, and a target has a limit of new JVMs. The worker pool then
  replaces the new JVM of MC-0084.

<!-- SECTION:DESCRIPTION:END -->
