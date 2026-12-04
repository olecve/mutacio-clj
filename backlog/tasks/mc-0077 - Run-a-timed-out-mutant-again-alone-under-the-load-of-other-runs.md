---
id: MC-0077
title: "Run a timed-out mutant again alone, under the load of other runs"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0062", "MC-0068"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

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

<!-- SECTION:DESCRIPTION:END -->
