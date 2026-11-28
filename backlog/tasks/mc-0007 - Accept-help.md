---
id: MC-0007
title: "Accept --help"
status: Idea
labels: ["cli"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`--help` prints "Unknown option" before the usage.

### Why

A user who tries `--help` first sees an error.

### Fix

```clojure
[nil "--help" "Print the usage and exit 0"]
```

### Notes

Exit 0 with the usage, as other tools do.

<!-- SECTION:DESCRIPTION:END -->
