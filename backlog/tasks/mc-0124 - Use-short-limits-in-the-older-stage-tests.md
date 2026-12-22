---
id: MC-0124
title: "Use short limits in the older stage tests"
status: Idea
labels: ["tests"]
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-22"
references: ["https://github.com/olecve/mutacio-clj/pull/72"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Some tests in `test/mutacio/run_test.clj` pass long limits: the selected-timeout test allows 100 seconds, and the older
stage helpers use 10 seconds. CLAUDE.md asks for a few seconds, so a mutant that breaks what a test waits on fails it
fast. With these limits, one such mutant can cost minutes.

The first review round of PR 72 named the tests near lines 535, 1733, 1758 and 2020 of `run_test.clj` (on the PR
branch).

### Fix

Use short limits and set baseline times by hand. Where a test is about a large limit, stub the run instead of waiting
for it.

### Acceptance checks

- [ ] No test in `run_test.clj` waits longer than a few seconds when what it waits on breaks.

### Origin

The first review round of PR 72, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
