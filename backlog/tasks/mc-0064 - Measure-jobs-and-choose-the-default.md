---
id: MC-0064
title: "Measure --jobs and choose the default"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0105"]
created_date: "2026-12-03"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The existing serial measurements show costs, but do not establish worker gains or result parity. Baseline recording must
be measured before mutant scheduling. The default stays serial until measurements justify a change.

### Fix

Deliver two measurement parts. MC-0105 gates the baseline part. The mutant part waits for MC-0016 and MC-0077, without
blocking baseline measurements.

1. **Baseline first, ADR 0019.** On one commit and machine, compare no `--jobs` with jobs 1, 2 and 4. Include edited
   inputs that force recording, `--fresh`, and unchanged exact reuse. Use this repository and the cljs-patrol case in
   MC-0102. Keep other machine load controlled and report it.
2. **Mutants later, ADRs 0011 to 0013.** After parallel mutants ship, repeat end-to-end comparisons with the same
   inputs. Compare mutant IDs, outcomes and `killed-by`, stages, own-test attribution, timeout confirmation and
   all-process memory. Explain every outcome difference. Decide the batch cap and compare one mutant per request with
   capped batches.

For baseline measurements, record:

- Baseline wall time and complete command time, with worker startup/load, scan, merge, snapshots, guard and write.
- Accepted job work, fixture-inclusive job duration, failed/retried work, worst worker, idle time and straggler time.
- Dispatch count, message bytes, parse work, grouping overhead and duplicated load cost.
- Peak total RSS, including resident main, workers, explicit heaps and JVMs that tests start.
- Namespace-only versus hybrid namespace/single-test units. Include all eligible `mutacio.main-test` singles.
- Historical timing hints versus count balancing, with absent hints, stale hints and newly added tests.
- Accepted full-suite work sum versus actual serial full-suite duration and resulting default timeout estimates.
- Full current inventory, calls, conservative flags and global plain fallback. Compare later serial mutant outcomes too.

Exact reuse must start no baseline worker. Verify same-command fresh reuse across children. Keep main wall phases
separate from worker work sums. Do not count a shared baseline once for each target's command duration.

Write measurements in dated Outcomes of the relevant Proposed ADRs. Accept or revise each phase from its own evidence.
The baseline release does not need ADR 0011's mutant throughput target to prove a baseline gain. Keep the command opt-in
until both parity and useful gain are measured. Add `auto` only against free core locks.

### Acceptance checks

- [ ] Baseline comparisons cover serial and jobs 1/2/4, edited inputs, fresh runs and unchanged reuse on the same commit
      and machine.
- [ ] Tables separate baseline wall gains from worker work, startup duplication and later mutant scheduling gains.
- [ ] Calls and outcomes match, or each difference is explained and resolved before acceptance.
- [ ] Hybrid/count/historical comparisons include fixtures, hooks, missing hints and new tests.
- [ ] The work-based timeout estimate remains safe for serial every-test mutants. Memory includes every process.
- [ ] Baseline results are recorded before mutant measurements. ADR 0019's Confirmation is checked independently.
- [ ] Later mutant comparisons meet or revise ADR 0011's throughput target, with no unexplained outcome or `killed-by`
      differences.
- [ ] Default and batch-cap choices cite the measured numbers. No default changes from an unmeasured estimate.

### Changes 2026-12-11

Replaced the full-task dependency on MC-0016 with MC-0105 for the first measurement part. The mutant part still waits
for MC-0016 and MC-0077. Baseline measurements and ADR 0019 acceptance can happen first. The original fresh-only
comparison remains below as history.

<!-- SECTION:DESCRIPTION:END -->

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

### Problem

[ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md) stays Proposed until a measurement confirms it,
and the run in the main JVM, without `--jobs`, stays the default until then.

### Fix

- On one commit and an idle machine, full runs with `--fresh` without `--jobs`, and with 1, 2 and 4 workers. Record the
  times, the outcomes, the `killed-by` of each mutant, the timeouts, and the memory of all processes.
- Explain each difference of an outcome.
- Write the numbers in an Outcome of ADR 0011, set it to Accepted or change it, and choose the default of `--jobs`.
- Decide the cap of a batch, and whether one mutant for each request is better.
