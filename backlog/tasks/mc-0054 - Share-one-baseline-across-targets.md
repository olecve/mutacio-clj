---
id: MC-0054
title: "Share one baseline across targets"
status: Idea
labels: ["run"]
milestone: m-0
dependencies: ["MC-0060"]
created_date: "2026-12-02"
updated_date: "2026-12-03"
references: []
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
