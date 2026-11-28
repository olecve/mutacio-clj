---
id: MC-0004
title: "Track which operators mostly end up harmless"
status: Idea
labels: ["report"]
created_date: ""
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Some operators may produce mostly equivalent or skipped mutants, which is noise.

### Why

Google found relational and logical swaps useful most often and dropped one operator (ABS) completely (arXiv
2102.11378).

### Fix

Count the planted, caught, gap and skipped mutants of each operator. Drop or demote the operators that are mostly noise.
The skip markers give a reason for each skipped mutant.

### Origin

Moved from cljs-patrol CP-0064, where the runner started.

<!-- SECTION:DESCRIPTION:END -->
