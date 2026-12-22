---
id: MC-0120
title: "Stop on a restore error whose exception has no message"
status: Done
labels: ["run", "bug"]
priority: high
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-22"
references: ["https://github.com/olecve/mutacio-clj/pull/72", "https://github.com/olecve/mutacio-clj/pull/73"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When loading the original definition back fails, `run-mutant-stage*` in `src/mutacio/run.clj` stores `(ex-message e)` as
`:restore-error`. An exception with no message, such as `(RuntimeException.)`, gives `nil`. `run-mutant` and `run-batch`
read `nil` as a good restore. The run then goes on with a namespace that can still hold the mutant: a later plan check,
or a later mutant, runs on mutated code.

The first review round of PR 72 reproduced it: after a restore that threw an exception with no message, the runner
started the next check, loaded four times, returned `:passed`, and gave no stop reason. The same code is on `main`.

### Fix

Always store a value: `(or (ex-message e) (str (class e)))`, or keep the exception and test for its presence.

### Acceptance checks

- [x] A regression test throws an exception with no message on restore and fails without the fix.
- [x] The run stops with the restore error, as it does for an exception with a message.

### Origin

The first review round of PR 72, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
