---
id: MC-0012
title: "Run the test most likely to fail first"
status: Idea
labels: ["run"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A mutant's tests run in their usual order, and the run stops at the first failure. A test that runs late makes a killed
mutant cost more.

### Why

Heretic orders the tests. Running first the test that killed the definition's other mutants, or the fastest one, makes
most mutants end sooner.

### Fix

Order each mutant's selected tests by the tests that killed the other mutants of its definition, then by their time in
the baseline.

### Notes

The outcome stays the same. Only the time changes.

<!-- SECTION:DESCRIPTION:END -->
