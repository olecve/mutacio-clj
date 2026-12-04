---
id: MC-0069
title: "Write one machine-readable result for a run of several targets"
status: Next
labels: ["report", "cli"]
priority: high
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

Agents that check a run wrote their own JSON status file for each command, and scripts that merge the EDN reports of the
targets (feedback from a consumer project, 2026-12-04).

### Fix

- One file for the whole run: for each target its exit status, counts, survivors and gaps with their ids, and duration,
  and the totals and the exit code of the run. This is what an agent or a CI step reads.

- When `-r` names a path that ends in `.edn`, write one file: a map from each target to its report, and the totals.
- A path that does not end in `.edn` stays a folder with a file for each target, as now.
- The option table says `-r PATH` and both cases. `--html` keeps one page for each target.

### Origin

Feedback from a run of v0.1.4 with 8 targets on a consumer project, 2026-12-04.

<!-- SECTION:DESCRIPTION:END -->
