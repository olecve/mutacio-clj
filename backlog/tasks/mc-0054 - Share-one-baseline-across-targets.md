---
id: MC-0054
title: "Share one baseline across targets"
status: Done
labels: ["run"]
milestone: m-0
dependencies: ["MC-0060"]
created_date: "2026-12-02"
updated_date: "2026-12-03"
references:
  - https://github.com/olecve/mutacio-clj/pull/24
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

After MC-0006, a run over several targets in one JVM still runs a baseline of all the tests for each target. On this
repository, one baseline takes about 18 s, so 8 targets spend about 2.5 min on baselines.

### Fix

Run the baseline once, and record the test calls of the definitions of every target in it. Each target then takes its
test plans from that record.

The baseline also gives the file guard the files that the tests write on each run: `mutate-source` takes a snapshot
before and after it, and `guard/start` lets those files change when their bytes stay the same. Keep these files for each
target, and take a new reference snapshot before each target, so that the report files of an earlier target do not count
as a change. Test it with two targets of the `logs-result` scenario.

### Notes

[ADR 0010](../../docs/adr/0010-run-several-targets-in-one-command.md) lists this as its third step, after the child JVMs
of MC-0053. A run with the same key that reuses every mutant needs no baseline, as now. A run with `--iterate` after a
change of the sources keeps its baseline, so that changed tests run and the record of test calls is new.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- Read the scope and cache of every target before running tests. Run one baseline when any target needs it.
- Record coverage under `[target definition]` symbol pairs, with test symbols and the time of each test. Keep the
  selection metadata and the fallback that turns selection off for every target when recording alone breaks tests.
- Give each target its own view of the shared record. Keep cached runs without tests and the baseline after source edits
  with `--iterate`.
- Keep the baseline file hashes for each target. Take a new reference snapshot before each target, so earlier reports do
  not count as test changes. Check this with two targets of `logs-result`.
- Print one baseline for the run, with the covered targets when there are several. Keep the one-target text and the
  child JVM, apply and restore paths.
- Update the reference and guide. Add tests in `main-test`, `run-test` and `guard-test` and test-project fixtures.

## Verification

- The full test suite, cljfmt, clj-kondo and Markdown formatting pass.
- Mutation checks cover `prepare-source`, `shared-baseline`, `mutate-source` and `mutate` in `mutacio.main`, with all
  tests and with `mutacio.main-test` alone. Both kill all 50 mutants, with no survivors or timeouts.
- `run` and `guard` keep their namespace skip markers, since mutating them can break the runner itself.
