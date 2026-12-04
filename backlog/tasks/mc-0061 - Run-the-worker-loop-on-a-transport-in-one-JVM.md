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

[ADR 0012](../../docs/adr/0012-talk-to-workers-in-edn-over-a-loopback-socket.md) has a worker loop and a loop of the
main JVM that send messages. They must work before any process starts, so that tests can drive them.

### Fix

- The worker loop: `:hello`, `:init` with the targets, the tests and the options, load, `:baseline-started`, run all
  tests once with the fallback of `run/baseline` when coverage recording fails, `:ready`, wait for `:coverage`, then for
  each `:batch` the `:plan` with its timeout, and `:started`, `:result` and `:done`.
- An outcome stays apart in the main JVM until a check of the file guard after it finds no change. Only then does it go
  to the cache. A timeout stays apart until its second run alone. The worker waits for `:checked` after each `:result`.
  A test changes a file in one mutant and undoes it in the next, with the messages handled late, and the run stops. A
  mutant that a stuck plan skips is not reached, so a target is complete when each mutant has an outcome or is not
  reached.
- The loop of the main JVM: one function of its state and one message. It drops a message whose `:generation` no longer
  holds its slot, with a test of a late `:result` from a worker that was replaced. It owns the queue of batches, the
  assignments, the deadlines, the cache and the progress.
- A transport between them in one JVM, with two queues. Tests give the loop messages with no process.
- Behind a hidden option, a run goes through the two loops in one JVM, with the same outcomes as now.

<!-- SECTION:DESCRIPTION:END -->
