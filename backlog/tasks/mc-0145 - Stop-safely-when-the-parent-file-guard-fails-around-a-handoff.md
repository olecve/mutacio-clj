---
id: MC-0145
title: "Stop safely when the parent's file guard fails around a handoff"
status: Done
labels: ["guard", "bug"]
priority: high
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-25"
references: ["https://github.com/olecve/mutacio-clj/pull/81", "https://github.com/olecve/mutacio-clj/pull/84"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A stuck test in the command's JVM can keep a `with-redefs` that makes the guard throw, such as a `shell/sh` that throws.
`handoff-stop` and the guard checks before and after a replacement JVM in `src/mutacio/main.clj` (about lines 1253 to
1263 and 1290 to 1292) call the guard without a catch. When it throws, the exception leaves before the handoff mutant's
cached outcome is dropped and before the reports are written.

### Evidence

The astra review of PR 81 reproduced it. It was there before PR 81.

### Fix

Share the protected guard check of `run-batch` with these paths. Drop the handoff mutant's outcome, keep the child's
stop facts, and return a stop with `:file-check-failed`.

### Acceptance checks

- [x] A test: the parent's guard throws after a child ends, the handoff mutant's outcome is dropped, and the run ends
      with a report and exit 2.

### Origin

The astra review of PR 81, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
