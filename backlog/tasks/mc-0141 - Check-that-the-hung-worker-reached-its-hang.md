---
id: MC-0141
title: "Check that the hung worker reached its hang"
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

The hung worker test in `test/mutacio/socket_worker_test.clj` (about line 252) never checks that the worker reached the
planned hang. A worker that stalls before it loads the fixture gives the same timeout, and the test still passes.

### Evidence

The astra review of PR 79 found it. It was there before PR 79.

### Fix

Check that the worker's output has `worker hangs in load`.

### Acceptance checks

- [x] The test fails when the worker stalls before it loads the fixture.

### Origin

The astra review of PR 79, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
