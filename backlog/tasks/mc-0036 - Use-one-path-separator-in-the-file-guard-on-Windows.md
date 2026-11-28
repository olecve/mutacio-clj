---
id: MC-0036
title: "Use one path separator in the file guard on Windows"
status: Idea
labels: ["code", "bug"]
priority: medium
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Snapshot keys use the native `Path.toString`, but the skip rules and git's output use `/`, and parent paths are split on
`/` only. On Windows, nested skip paths do not match.

### Failure scenario

On Windows, an editor writes `.clj-kondo/.cache/x` during a run. The snapshot has `.clj-kondo\.cache\x`, which does not
match the `.clj-kondo/.cache` rule, so the guard stops the run with exit 2 for a write it should skip. Nested paths that
git ignores have the same problem.

### Evidence

`src/mutacio/guard.clj:107` uses `Path.toString` for keys; `src/mutacio/guard.clj:78` splits on `/`.

### Fix

Write all relative paths with `/` in snapshots and rules, and convert only at the file system calls.

### Notes

Severity: medium. Not run on Windows. Read from the code only. Found by the full code review of 2026-11-28, at commit
49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
