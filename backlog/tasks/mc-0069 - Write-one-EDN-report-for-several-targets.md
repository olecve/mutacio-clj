---
id: MC-0069
title: "Write one EDN report for several targets"
status: Idea
labels: ["report", "cli"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

With several targets, `-r report.edn` makes a folder named `report.edn/` with one `<target>.edn` in it for each target.
The reference says so in the paragraph on several targets, but its option table calls the option `-r FILE`, and a folder
with a file name surprises. An agent that checks a run wants to read one EDN file and look for survivors.

### Fix

- When `-r` names a path that ends in `.edn`, write one file: a map from each target to its report, and the totals.
- A path that does not end in `.edn` stays a folder with a file for each target, as now.
- The option table says `-r PATH` and both cases. `--html` keeps one page for each target.

### Origin

Feedback from a run of v0.1.4 with 8 targets on a consumer project, 2026-12-04.

<!-- SECTION:DESCRIPTION:END -->
