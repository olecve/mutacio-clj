---
id: MC-0011
title: "Evaluate again the code that captured a mutated function"
status: Idea
labels: ["run"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A value that holds a function, such as a `partial` or a `def` that calls a function when the namespace loads, keeps the
original. Mutants that only it reaches survive, or show no coverage.

### Why

Heretic reloads the mutated namespace and the namespaces that depend on it
([reloader.clj](https://github.com/parenstech/heretic/blob/45ed7c7deffd5fee1b3050efa7396d0113b30a4f/src/heretic/reloader.clj)),
so captured values see the mutant.

### Fix

Find the definitions in the target that refer to the mutated one at load time, and evaluate them again with the mutant,
then restore them.

### Notes

ADR 0001 records this limit. MC-0001 is a related check. MC-0091 warns about the same effect from a cached value, such
as a top-level `delay`.

<!-- SECTION:DESCRIPTION:END -->
