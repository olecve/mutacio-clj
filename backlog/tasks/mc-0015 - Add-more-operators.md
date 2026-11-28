---
id: MC-0015
title: "Add more operators"
status: Idea
labels: ["operators"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner swaps core operators, changes integers and replaces a body with `nil`.

### Why

Heretic lists 81 operators, such as threading macros, collection functions, lazy and eager pairs, keywords and
constants. mutator and clj-mutate add `if-let` and `when-let` swaps. None of them removes an element, a branch or a
threading step, or changes a string literal; those kinds come from Stryker, cargo-mutants and PIT, and MC-0048 covers
them.

### Fix

Pick operators that find real gaps, one group at a time, and measure each group on a real project.

### Notes

MC-0004 measures which operators are noise. Do it first, or with MC-0048, the first group.

<!-- SECTION:DESCRIPTION:END -->
