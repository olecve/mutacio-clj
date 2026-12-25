---
id: MC-0153
title: "Keep the child's stop message when the command's file check stops the run"
status: Idea
labels: ["bug", "file-guard", "report"]
priority: low
dependencies: []
created_date: "2026-12-25"
updated_date: "2026-12-25"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`handoff-stop` in `src/mutacio/main.clj` keeps the child's stop message only when the child stopped for changed files or
a failed file check. When the child stopped for another reason, such as a failed restore or a crash, and the command's
file check then finds a change or fails, the new stop replaces `:stopped`. The console and the HTML page lose the
child's warning, such as that the namespace stays mutated, while `:restore-error` stays in the summary.

### Evidence

The astra review of the MC-0145 change. The changed-file path did this before MC-0145; MC-0145 adds the same for a
failed check.

### Fix

Keep the command's stop reason, which stops the whole run, and add the child's message after the command's own on a new
line.

### Acceptance checks

- [ ] A test: a child stops on a failed restore, the command's file check finds a change, and the stop message has both.

### Origin

The astra review of the MC-0145 change, 2026-12-25.

<!-- SECTION:DESCRIPTION:END -->
