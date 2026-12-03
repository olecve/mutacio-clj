---
id: MC-0060
title: "Keep plans, coverage and results as plain data"
status: Done
labels: ["run"]
milestone: m-0
dependencies: []
created_date: "2026-12-03"
updated_date: "2026-12-03"
references:
  - https://github.com/olecve/mutacio-clj/pull/21
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A worker JVM must send its plans and outcomes to the main JVM
([ADR 0011](../../docs/adr/0011-run-mutants-in-parallel-worker-jvms.md)). Today they hold things that cannot leave a
JVM: a mutant holds rewrite-clj zippers (`:form-loc`, `:wrapper`), and test plans, coverage and `killed-by` hold Vars.

### Fix

- Plans, coverage and results hold test symbols, not Vars. Only the code that runs the tests resolves them.
- A worker can make the mutants of a definition again from the source, by their ids.
- `run/run-all` is split into a function that runs one batch: the mutants of one definition, with its plan.
- Nothing changes for the user. The tests and a full run show the same outcomes.

<!-- SECTION:DESCRIPTION:END -->
