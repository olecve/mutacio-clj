---
id: MC-0108
title: "Write the report after each target"
status: Next
labels: ["report", "run"]
dependencies: []
created_date: "2026-12-16"
updated_date: "2026-12-16"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A run of several targets writes its combined EDN report only at the end. When CI cancels the run, every result is lost.
On 2026-12-15, the mutation check of PR 58 was cancelled at its 60-minute limit. It had finished all of `mutacio.main`
and 46 mutants of `mutacio.socket-worker`, but it left no report and no artifact. The survivors of `mutacio.main` were
only in the log, and those of `mutacio.socket-worker` were only counts.

### Fix

- Write the EDN report, and the HTML page when asked for, after each target. The last write has the same content as
  today.
- Mark a report that does not cover all targets, so that a reader and the job summary do not take it for a full run.
- Write to a temporary file and move it into place, so a run that ends during a write leaves the previous report.
- The write must not trip the file guard or change a cache key, also when the report is inside the project.
- Decide whether to write after each definition too. One large target can take most of the time.

### Acceptance checks

- [ ] A run ended after its first target leaves a readable report with that target, marked as partial.
- [ ] A full run's report is the same as today.
- [ ] The job summary of a cancelled run shows the finished targets and says that the run is partial.
- [ ] A report path inside the project stops no run.

<!-- SECTION:DESCRIPTION:END -->
