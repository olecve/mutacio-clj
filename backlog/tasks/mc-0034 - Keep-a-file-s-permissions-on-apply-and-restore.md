---
id: MC-0034
title: "Keep a file's permissions on --apply and --restore"
status: Done
labels: ["code", "bug"]
priority: medium
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/10
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`write-whole` writes to a temporary file and moves it over the source. The temporary file gets only owner read and write
permissions, so the source file loses its other permissions.

### Failure scenario

Apply and restore a mutant in a source file with mode `0755`. Its text comes back, but its mode becomes `0600`: the file
cannot run, and git shows a mode change. A file that the group could read loses that access too.

### Evidence

`src/mutacio/apply.clj:41` (`write-whole`) creates the temporary file without copying the original's attributes.

### Fix

Copy the original file's permissions, and other attributes where the file system has them, onto the temporary file
before the move.

### Notes

Severity: medium. Checked against the code and the JDK source. Not run, because the review could not write files. Found
by the full code review of 2026-11-28, at commit 49fdcfb.

<!-- SECTION:DESCRIPTION:END -->
