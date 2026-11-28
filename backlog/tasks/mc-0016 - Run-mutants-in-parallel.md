---
id: MC-0016
title: "Run mutants in parallel"
status: Idea
labels: ["run"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner runs one mutant at a time in one JVM.

### Why

mutator and clj-mutate run mutants in parallel, each worker on its own copy of the files.

### Fix

Decide in an ADR: several worker JVMs each with a part of the mutants, or keep one JVM. Evaluating forms in parallel in
one JVM is not safe.

### Notes

A CI runner with few cores gains little. Measure first.

<!-- SECTION:DESCRIPTION:END -->
