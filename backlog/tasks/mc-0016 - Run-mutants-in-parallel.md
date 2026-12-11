---
id: MC-0016
title: "Run mutants in parallel"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0105", "MC-0063", "MC-0077"]
created_date: "2026-11-28"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The first parallel release records the baseline in workers, then runs mutants serially in main. Once that gain is
measured, mutant and plan work can also use those workers. The old batch estimate predates staged checks and does not
describe the current cost.

### Fix

After MC-0105, extend the same `--jobs N` option to mutants, as ADR 0011 plans and
[ADR 0019](../../docs/adr/0019-record-the-baseline-in-parallel-worker-jvms.md) stages. Keep the workers warm after
baseline merge. Give them the merged record before any mutant batch. On exact baseline reuse, start only workers needed
for mutants. Run no redundant full baseline.

- Feed capped batches of one definition, most costly first. Use plan-check cost plus expected executed stages and mutant
  count. Include the cost of a possible later full-plan check. Historical costs only order work and never change
  outcomes. Compare this model with the old count-times-test-cost estimate in MC-0064.
- Complete the mutant portions of MC-0061, MC-0062 and MC-0063 before N mutant workers. Reconstruct ids from source and
  validate hashes. Model stage checks, expansion, timeout updates and restore phases. Each definition checks its own
  stages even when another definition has the same tests.
- Keep results pending until main's guard approves them and sends `:checked`. A changed file invalidates all pending
  outcomes active since the last clean check. Keep project-write and private-resource restrictions. Tests must await
  their work.
- MC-0077 confirms timeouts under load before they count or enter the cache. It ships with N mutant execution. MC-0068
  provides core locks and exclusive retry. Baseline-only delivery does not wait for this machinery.
- Main owns assignments, source-ordered complete results, per-definition progress, cache writes, user reports and exit
  severity. Summarize a definition only with all its outcomes, including cached results and no-coverage upgrades. Keep
  `killed-by`, own-test attribution and restart metadata through stage expansion and retries.
- Account for main, explicit worker heaps, compiler/GC threads and test-created JVMs. Record stage, queue, dispatch,
  guard, replacement and worker work times separately from command wall time.

No `--jobs` preserves the serial path. `-a` keeps the baseline serial and preserves its whole-suite mutant semantics.
MC-0073 cross-run sharing and MC-0080 persistent runners remain outside this task.

### Acceptance checks

- [ ] Baseline merge and guard approval precede every mutant. Reuse starts no baseline jobs.
- [ ] One worker gives the serial mutant IDs, outcomes and `killed-by`. Stages and own-test results remain correct.
- [ ] Jobs 2 and 4 retain ordered results and complete per-definition summaries across split batches and cached work.
- [ ] Stage expansion updates deadlines. A pending result cannot enter the cache before a clean guard check.
- [ ] MC-0077's load-induced timeout can survive the isolated retry. Unconfirmed timeouts stay uncached with exit 2.
- [ ] Measure plan checks, executed mutant stages, throughput, imbalance, startup reuse, guard overhead and peak total
      memory. Explain outcome differences before changing the default.

### Changes 2026-12-11

Added MC-0105 as a dependency. Parallel baseline and its measurements come first. Changed batch costs to include staged
checks and expected execution. Kept the 2026-12-03 measurement below as history. The same option extends to mutants
later. No separate baseline command option is introduced.

<!-- SECTION:DESCRIPTION:END -->

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

### Problem

The runner runs one mutant at a time in one JVM.

### Why

mutator and clj-mutate run mutants in parallel, each worker on its own copy of the files.

### Fix

`--jobs N`, as [ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md) decides: the main JVM feeds N
long-lived worker JVMs with batches of definitions, the most costly first, and the workers take the next batch when they
are free. Evaluating forms in parallel in one JVM is not safe.

Before it can be on:

- The file guard checks the whole working directory, so a file that a test of one child writes stops another child.
- The tests of two children can use the same port, database or temporary file.
- The output of each worker goes to `.mutate-cache/workers/N.log`, and only its last lines show when it fails, as ADR
  0011 says. The progress shows a line for each definition when its batch ends.

### Notes

A CI runner with few cores gains little. Measure first.

A target is a bad unit of work for N JVMs. On 2026-12-03, on commit `6ccafe0`, one JVM ran `apply`, `error`, `parser`,
`progress` and `report` with `--fresh` in 717 s, and the 91 mutants of `report` took 331 s of it. With one target for
each child, the other children wait for `report`. Give the work in batches of definitions instead, the most costly batch
first, with the cost from the tests that each plan runs and their times. One baseline for all children (MC-0054) gives
those plans and times.

The same measurement showed no slowdown of one long JVM: the mutants of `report` took 331 s after the four other
targets, and 348 s alone in a new JVM. So the children need no replacement after a set amount of work. A new JVM gave 3
timeouts in `print-report` where one JVM killed the mutants, so the outcomes of the modes can differ through timeouts.
Two runs of the same mode took 865 s and 717 s, so compare times only on runs close together, on a cool machine.
