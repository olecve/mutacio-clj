---
id: MC-0017
title: "List the mutants without running the tests"
status: Idea
labels: ["cli"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A run always runs the tests, so a check of what would be mutated costs a full run.

### Why

mutator and clj-mutate have a scan mode. It shows the scope of `-s` or `-d` in seconds.

### Fix

Add an option, such as `--list`, that prints each mutant's id, line and swap, and exits 0.

<!-- SECTION:DESCRIPTION:END -->
