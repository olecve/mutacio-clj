---
id: MC-0077
title: "Run a timed-out mutant again alone, under the load of other runs"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0062", "MC-0068"]
created_date: "2026-12-04"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Parallel mutant workers and overlapping runs can cause a timeout that would survive alone. The current immediate 3x
retry can remain under load. It cannot confirm that outcome. Baseline-only workers create setup failures, never kills,
so their first release does not need this task.

### Fix

Apply ADR 0011's timeout policy and ADR 0014's exclusive-machine rules only when enabling parallel mutants. Ship this
with MC-0016. MC-0105 stops its baseline workers before serial mutants, and does not depend on this task.

- Defer parallel mutant timeouts. Keep them out of the cache until an isolated retry completes. End the run's other
  workers and request exclusive machine access through MC-0068. Active baseline workers of another run also prevent
  exclusive access, even without a core lock.
- If the bounded wait ends, report "timed out under load" apart, keep it uncached and exit 2. Report that programs
  outside mutacio and JVMs that tests start are outside the lock budget.
- Replay the checked test stages and any required full-plan expansion in the retry worker. Preserve `killed-by`,
  own-test result, stage timeout data and restore metadata from the accepted retry.
- Separate ordinary test timeout, live stuck thread, supervisor deadline and crash. A stuck worker cannot be reused for
  retry. Keep ADR 0016 and MC-0063's continuation and stop rules.
- Before delivery, specify whether the immediate default 3x retry remains or the deferred isolated retry replaces it.
  Document explicit-timeout behavior. Do not silently extend an explicit limit or treat an unconfirmed timeout as
  caught.
- Time the wait, shutdown, startup/load, plan checks and isolated attempt as separate phases. No replacement performs a
  redundant full baseline. It receives merged coverage and checks its plans.

### Acceptance checks

- [ ] A load-induced mutant timeout that survives alone becomes a survivor and keeps the accepted retry's attribution.
- [ ] A run stopped before retry leaves no cached timeout. A run unable to obtain exclusive access exits 2 with an
      unconfirmed outcome.
- [ ] Other runs' baseline workers block the retry. A new worker waits while exclusive access is held.
- [ ] Staged full-plan expansion, own-test execution and retry metadata survive the isolated replay.
- [ ] Tests distinguish ordinary timeout, stuck thread, deadline and crash, including explicit-timeout behavior.
- [ ] Baseline job timeout remains a fatal setup error. No baseline-only path depends on this mutant mechanism.

### Changes 2026-12-11

Made this required only for parallel mutants. MC-0105 is independent of it. Added current staged-plan replay and
attribution rules. The immediate 3x retry versus deferred retry policy still needs an explicit choice. The earlier
problem and proposal remain below as history.

<!-- SECTION:DESCRIPTION:END -->

## History before 2026-12-11

The text below records the earlier scope. The current scope is above.

### Problem

MC-0058 gave a mutant that times out under the default timeout a second run with three times the limit
([#26](https://github.com/olecve/mutacio-clj/pull/26)). With `--jobs N`, the workers of this run and of other runs load
the same cores, so that second run can time out again for the load alone, and a timeout can hide a survivor.

### Fix

As [ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md), "Timeouts", and
[ADR 0014](../../docs/adr/0014-keep-mutation-runs-apart.md), "The second run of a timeout is alone, or its outcome stays
open", decide:

- With `--jobs` greater than 1, a mutant that timed out runs again at the end, in one worker of its run, after the run
  ended its other workers, and while no worker of any run runs (the machine lock of MC-0068).
- Until that second run, the timeout does not go to the cache, so a run that stops before it runs the mutant again.
- When the run cannot have the machine to itself within the limit, the outcome stays "timed out under load": no cache,
  listed apart, exit code 2.
- A regression test has a mutant that times out under the load of other workers and survives alone, and the report shows
  it as survived.
