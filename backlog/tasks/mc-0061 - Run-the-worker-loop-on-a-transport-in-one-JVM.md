---
id: MC-0061
title: "Run the worker loop on a transport in one JVM"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0060", "MC-0054", "MC-0104"]
created_date: "2026-12-03"
updated_date: "2026-12-14"
references: ["https://github.com/olecve/mutacio-clj/pull/57"]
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

- [x] Sequential queue tests cover the full baseline lifecycle, whole hooks/once fixtures, split singles, and global
      plain fallback.
- [x] Missing work, failed jobs, duplicate replies and old generations cannot produce a complete baseline.
- [ ] No test job starts before the load barrier and snapshot. No mutant starts before merged coverage.
- [x] A hidden in-JVM path gives serial calls and conservative flags without a new process.
- [ ] Later mutant checks cover stage expansion, timeout updates, late results and `:checked` before the next mutant.
- [ ] A file change followed by an undo in the next mutant stops the run, even when messages are handled late.
- [x] Loop and job times remain distinct. Main alone writes the cache and reports.

### Changes 2026-12-11

Reordered for baseline jobs first and mutant batches later. Added MC-0104 as a dependency. The baseline portion gates
MC-0062 and MC-0105. The mutant portion gates MC-0016, without delaying baseline delivery. The earlier full-suite
startup and single-plan descriptions remain below as history.

### Baseline implementation 2026-12-14

The baseline portion is implemented. The mutant portion remains open.

- `mutacio.transport/Transport` has send and receive-with-timeout operations. A pair of endpoints uses two queues.
  `mutacio.worker/step` handles one command. `mutacio.worker/loop!` receives commands until stop. Main's
  `baseline-state` accepts replies and `baseline-loop` drives the lifecycle. MC-0062 can supply socket endpoints to
  these same functions, without the queue driver's `:advance!` callback.
- Messages are plain EDN maps: `:init`, `:loaded`, `:snapshot`, `:baseline-job`, `:job-started`, `:job-completed`, and
  `:stop`. Every message carries run, slot, generation and input fingerprint. Job messages also carry a job ID. The
  fingerprint includes ordered targets, ordered test namespaces, their available source bytes and result options. Both
  receivers validate shape and identity. Main owns the complete assignment manifest and accepts each job once. Old
  generations and duplicate or late replies cannot fill missing work. A wrong current input stops setup.
- The hidden programmatic `:mutacio.main/baseline-workers` option in main selects the loop. There is no CLI option. The
  direct `in-jvm-baseline` entry supports comparisons. Workers have separate state and queue pairs, with no new threads
  or processes. The caller pumps one command at a time. All workers load before the first snapshot, and all snapshot
  permissions precede jobs. Thus recording wrappers never overlap in this JVM. Already loaded namespaces use normal
  `require` semantics; these queue workers do not simulate fresh JVM state.
- Each job uses MC-0104's full inventory wrapping, fixtures, hooks, nested identities, retry and plain fallback. Main
  checks the accepted-work limit and merges with `run/merge-baselines`. One plain fallback disables selection globally.
  Missing or failed jobs and changed files stop setup with exit 2, without a baseline record or mutant work.
- Main stops workers before the final snapshot. A clean final guard check moves the coordinator from merged to ready for
  mutants. Only main publishes the merged baseline and reports. The folder lock remains held throughout. Explicit
  timeout and all-tests runs stay serial. Exact reuse starts no worker. Baseline keys distinguish serial and jobs modes,
  without the worker count; outcome keys do not change.
- Wall phases cover worker setup/load, dispatch, state processing, job wait, merge and stop. Job work and accepted times
  retain run, worker, generation, job and input identity, apart from wall phases. The reference and CI timing table
  describe these times. Main's two snapshots, guard and cache write keep their existing phases.

Verification covers serial coverage equality on `baseline-jobs` (each fixtures, once fixtures, hook and nested test
call), load and snapshot barriers, retry acceptance, global plain fallback, missing and failed jobs, duplicate replies,
stale generations, wrong fingerprints, replies that name another transport slot, bounded receive, message shapes and EDN
round trips. Other tests check the accepted-work limit with one worker, guard rejection before publication, main's
single record/report publication, exit 2, exact reuse at another worker count, serial option routing and timing fields.

Verification passed:

- `clojure -M:test`: 753 tests, 3056 assertions, no failures or errors.
- `clojure -M:cljfmt check src test test-projects`: all source files formatted correctly. Formatting fixes used
  `clojure -M:cljfmt fix src test test-projects`.
- `clojure -M:clj-kondo --cache false --lint src test test-projects`: zero errors and zero warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`, with Node v24.22.3 on PATH: all Markdown files pass.

No timing test needed an isolated rerun. No local mutation check was run; CI owns it. Mutant batches, `:checked`,
sockets, processes, worker supervision and core locks remain open.

ADR 0019 needs no change for this portion. The task's statement that duplicate and old-generation replies cannot produce
a complete baseline is interpreted as preventing them from filling missing assignments. A duplicate alongside all valid
required replies is ignored and does not fail a complete run. Socket authentication and process deadlines remain MC-0062
and MC-0063 work.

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
