---
id: MC-0142
title: "Check the ready time without the wall clock order"
status: Done
labels: ["test"]
priority: low
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/79", "https://github.com/olecve/mutacio-clj/pull/80"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`test/mutacio/worker_test.clj` (about line 199) checks that `:started-at-ms` is not later than `:ready-at-ms`. The start
time comes from the runtime bean and the ready time from the wall clock. When the system clock moves back past the JVM
start, the test fails.

### Evidence

The astra review of PR 79 found it. It was there before PR 79.

### Fix

Check that `:ready-at-ms` is a valid time, or give the worker a clock that the test controls.

### Acceptance checks

- [x] The test does not compare the wall clock with the JVM start time. It checks that the ready time falls between two
      wall clock reads around the step, so only a clock that moves back during the step fails it.

### Origin

The astra review of PR 79, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
