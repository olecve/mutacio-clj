---
id: MC-0007
title: "Accept --help"
status: Next
labels: ["cli"]
created_date: "2026-11-28"
updated_date: "2026-12-04"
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

Exit 0 with the usage, as other tools do. Also `-h`.

Reported again from a run of v0.1.5 on a consumer project, 2026-12-04: `--help` prints `Unknown option: "--help"` before
the usage text.

<!-- SECTION:DESCRIPTION:END -->
