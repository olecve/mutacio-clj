---
id: MC-0062
title: "Run one worker JVM over a socket"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0061"]
created_date: "2026-12-03"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

MC-0061 needs a real worker process. Its first round trip must carry a baseline job and record, without rerunning the
whole suite in every worker or mixing test output with the protocol.

### Fix

Use ADR 0012's loopback transport with the baseline lifecycle in
[ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md). Deliver baseline messages first. Mutant
batch messages follow for MC-0016.

- Open a `ServerSocket` on `127.0.0.1`, port 0. Start the hidden `--worker` entry. Send the port, run id and random
  token on stdin. Authenticate with bounded bootstrap waits. Assign worker slot and generation. Give the worker
  `mutacio.worker` and `MUTACIO_WORKER`.
- Send plain EDN maps, one per UTF-8 line. Validate shape and identities, bind printing limits and flush each message. A
  reader thread feeds the coordinator inbox. Keep output pipes drained to `.mutate-cache/workers/N.log`, with a bounded
  tail.
- Init carries all baseline targets and test namespaces in original order and result-affecting options. Load targets,
  then tests, under instrument recording. Send loaded, then wait for a job after the main snapshot barrier.
- Send baseline assignments, started/completed phase events, accepted record or setup failure, and job/worker stage
  times. Run only assigned work, with MC-0104 retries and plain fallback. Keep merge and publication in main.
- Project record data explicitly. Send no threads, Var snapshots, spec functions, zippers or guard atoms. Include input
  fingerprints, job identities and notes. A raw timed-out test result is not an EDN payload.
- Halt on parent connection loss. Main ends only its own `Process` objects, with bounded cleanup and a shutdown hook.
  Coordinate folder liveness with MC-0068 before a real worker can run.
- Time startup, load, messages, parse work and shutdown. Main owns user reports, caches and progress.

Later, carry mutant batches, source hashes and ids, merged coverage, staged plan events, results and `:checked`. A
replacement loads the original inventory and receives merged coverage. It does not record another full baseline. Worker
identifiers may name private resources. They must not change assertions or production branches. Use run identity as well
as worker identity for resources shared by different worktrees.

### Acceptance checks

- [ ] One real worker behind a hidden option runs an explicit baseline job and returns an EDN record with serial calls
      and conservative flags.
- [ ] Retry and plain fallback keep their job boundary. Baseline reuse starts no worker and no warmup suite.
- [ ] Full ordered loading preserves registrations and spec instrumentation. Stdout, stderr and child output cannot
      break messages.
- [ ] Bad tokens, malformed messages, wrong input identities, old generations and duplicate job replies do not publish
      work.
- [ ] Connection loss, Ctrl-C and child exit end only owned processes and leave no partial baseline record.
- [ ] Record Java startup/load, scan, wrap/tests/fixtures/unwrap, message bytes/parse time and merge costs.
- [ ] Later mutant messages preserve staged plan changes, source validation, guard acknowledgments and ordered results.

### Changes 2026-12-11

Changed the first socket milestone to baseline jobs. It uses the baseline portion of MC-0061. The folder and
child-liveness portion of MC-0068 gates real-worker delivery, not completion of its later timeout-retry work. MC-0105
uses this transport for N baseline workers. Mutant batches remain a later part of this task.

<!-- SECTION:DESCRIPTION:END -->

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

### Problem

The worker loop of MC-0061 runs in one JVM. It must run in a child JVM, with a protocol that the output of tests cannot
break ([ADR 0012](../../docs/adr/0012-talk-to-workers-in-edn-over-a-loopback-socket.md), "The protocol between the
JVMs").

### Fix

- The main JVM opens a `ServerSocket` on `127.0.0.1`, port 0, and starts one worker with `--worker`. It writes the port
  and a random token to the standard input of the worker, and sends `:init` with the targets, the tests and the options
  after the worker connects. The worker gets `-Dmutacio.worker=N` and `MUTACIO_WORKER=N`.
- One EDN map on each line, in UTF-8, with only plain data. One reader thread puts the messages on the inbox.
- The standard output and error of the worker go to `.mutate-cache/workers/N.log`. The main JVM keeps their last lines.
- A worker that loses its connection halts. The main JVM ends the worker from a shutdown hook.
- Behind a hidden option. One worker gives the same outcomes as the run in one JVM.
