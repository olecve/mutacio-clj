---
id: MC-0128
title: "Keep the restore error when a mutant also changed a file"
status: Idea
labels: ["run", "docs"]
priority: low
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-22"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When a mutant changes a file and its restore also fails, `files-changed-stop` in `src/mutacio/run.clj` (about line 1352)
puts the restore failure in `:stopped` but not in `:restore-error`, and the mutant is left out of the results.
`docs/reference.md` says the summary keeps the failure in `:restore-error`.

### Fix

Keep `:restore-error` on the target summary for this case, or say in the reference when it is missing.

### Acceptance checks

- [ ] A test of a file change with a failed restore checks `:restore-error` in the summary.

### Origin

The astra review of the MC-0120 change, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
