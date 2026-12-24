---
id: MC-0147
title: "Give a stop when forgetting or describing the stop fails"
status: Idea
labels: ["run", "bug"]
priority: medium
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/81"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

In `run-batch` in `src/mutacio/run.clj` (about lines 1435 to 1441), a failure in the `:on-forget` callback, or in
building the file-change stop (such as `guard/describe`), leaves the function. A child JVM then ends with no report.

### Evidence

The astra review of PR 81 reproduced it. It was there before PR 81.

### Fix

Catch these second failures and return a stop that ends the run, with a warning when the cache could not drop the
outcome. Let interrupts and cancellations through.

### Acceptance checks

- [ ] A test: `:on-forget` throws, and the run still ends with a stop and a report.

### Origin

The astra review of PR 81, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
