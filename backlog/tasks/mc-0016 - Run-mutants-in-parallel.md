---
id: MC-0016
title: "Run mutants in parallel"
status: Idea
labels: ["run"]
created_date: "2026-11-28"
updated_date: "2026-12-02"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner runs one mutant at a time in one JVM.

### Why

mutator and clj-mutate run mutants in parallel, each worker on its own copy of the files.

### Fix

`--jobs N`: run the targets in up to N child JVMs at the same time, on top of the child JVMs of MC-0053
([ADR 0010](../../docs/adr/0010-run-several-targets-in-one-command.md)). Evaluating forms in parallel in one JVM is not
safe.

Before it can be on:

- The file guard checks the whole working directory, so a file that a test of one child writes stops another child.
- The tests of two children can use the same port, database or temporary file.
- The parent keeps the output of each child and prints it per target.

### Notes

A CI runner with few cores gains little. Measure first.

<!-- SECTION:DESCRIPTION:END -->
