---
id: MC-0061
title: "Run the worker loop on a transport in one JVM"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0060", "MC-0054"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

[ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md) has a worker loop and a loop of the main JVM that
send messages. They must work before any process starts, so that tests can drive them.

### Fix

- The worker loop: `:hello`, load, run all tests once, `:ready`, then for each `:batch` the plan, `:started`, `:result`
  and `:done`.
- The loop of the main JVM: one function of its state and one message. It owns the queue of batches, the assignments,
  the deadlines, the cache and the progress.
- A transport between them in one JVM, with two queues. Tests give the loop messages with no process.
- Behind a hidden option, a run goes through the two loops in one JVM, with the same outcomes as now.

<!-- SECTION:DESCRIPTION:END -->
