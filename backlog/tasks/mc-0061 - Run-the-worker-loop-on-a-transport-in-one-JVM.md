---
id: MC-0061
title: "Run the worker loop on a transport in one JVM"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0060", "MC-0054", "MC-0104"]
created_date: "2026-12-03"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The loops must support explicit baseline jobs before they support mutant batches. The earlier startup sequence ran every
test in each worker. That would remove the intended baseline gain.

### Fix

Apply [ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md) to the loops in ADR 0012. Deliver
the baseline part first. MC-0104 supplies explicit jobs and a pure merge.

- Drive worker and coordinator loops through two in-JVM queues. Keep execution sequential in this transport. Concurrent
  wrapping or mutation would change shared Vars in one JVM.
- Model init, full ordered target/test load, loaded barrier, main snapshot, baseline dispatch, job completion and merge.
  A worker runs only its assigned namespace job or test list. Retain hooks, fixtures, nested identities, retries and
  plain fallback.
- Track run, worker slot, generation, job, input identity and the complete assignment manifest. Accept a job once.
  Ignore late or duplicate replies. A missing or failed job stops setup, with no record or mutants.
- Separate loaded, ready-for-baseline-job and ready-for-mutants states. No mutant can precede complete merge and guard
  approval. Any plain job fallback disables selection globally. Main owns publication, cache, reports and progress.
- Time state processing, dispatch and merge. Keep job work apart from main wall phases.

Later, add mutant batches under MC-0016. Send merged coverage before the first batch. Model each staged plan check and
later full-plan expansion, including phase and timeout updates. One immutable `:plan` before the batch is insufficient
after ADR 0017.

Keep results pending until the main guard sends `:checked`. A timeout under load stays uncached until MC-0077 confirms
it. Invalidate pending results of every batch active since the last clean guard check when a change appears. A target
completes only when each mutant has an outcome or is not reached.

### Acceptance checks

- [ ] Sequential queue tests cover the full baseline lifecycle, whole hooks/once fixtures, split singles, and global
      plain fallback.
- [ ] Missing work, failed jobs, duplicate replies and old generations cannot produce a complete baseline.
- [ ] No test job starts before the load barrier and snapshot. No mutant starts before merged coverage.
- [ ] A hidden in-JVM path gives serial calls and conservative flags without a new process.
- [ ] Later mutant checks cover stage expansion, timeout updates, late results and `:checked` before the next mutant.
- [ ] A file change followed by an undo in the next mutant stops the run, even when messages are handled late.
- [ ] Loop and job times remain distinct. Main alone writes the cache and reports.

### Changes 2026-12-11

Reordered for baseline jobs first and mutant batches later. Added MC-0104 as a dependency. The baseline portion gates
MC-0062 and MC-0105. The mutant portion gates MC-0016, without delaying baseline delivery. The earlier full-suite
startup and single-plan descriptions remain below as history.

<!-- SECTION:DESCRIPTION:END -->

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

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
