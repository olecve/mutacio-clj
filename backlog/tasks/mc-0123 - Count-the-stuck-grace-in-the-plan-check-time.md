---
id: MC-0123
title: "Count the stuck grace in the plan check time"
status: Idea
labels: ["run", "timing"]
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-22"
references: ["https://github.com/olecve/mutacio-clj/pull/72"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`check-stage*` in `src/mutacio/run.clj` times only `observed-tests`. When a check times out, `stuck?` then waits up to
half a second more for the test threads, outside that time. `:plan-ms` and `:plan-stages` miss that wait, while the
trace step has it. The first review round of PR 72 measured a check of 0 ms in `:plan-stages` and 505 ms in its trace
step.

### Fix

Time the whole check, the stuck decision included, for the report. Keep the time of the test run alone for the limit, if
the limit needs it.

### Acceptance checks

- [ ] A test: a check that times out records the grace in `:plan-ms` and `:plan-stages`.

### Origin

The first review round of PR 72, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
