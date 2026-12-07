---
id: MC-0010
title: "Run a mutant's tests in a worker JVM that can be stopped after a hang"
status: Idea
labels: ["run"]
created_date: "2026-11-28"
updated_date: "2026-12-02"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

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

<!-- SECTION:DESCRIPTION:END -->
