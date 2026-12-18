---
id: MC-0114
title: "Run the nightly check one job per target"
status: Done
labels: ["ci", "speed"]
dependencies: []
created_date: "2026-12-18"
updated_date: "2026-12-18"
references: ["https://github.com/olecve/mutacio-clj/pull/68"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The nightly check runs all targets one after the other in one job. Its time is the sum of the targets. It grew from 1
hour on 2026-12-14 to 3.5 hours on 2026-12-16, and the run of 2026-12-18 hit the job limit of 4 hours with no report. A
higher limit only hides a slow target, and a release should not wait hours for the check.

In the run of 2026-12-17 (2 h 8 min), `mutacio.main` took 98 min and `mutacio.socket-worker` 35 min. Each of the other
11 targets took under 2 min after the shared baseline of 9.5 min.

### Fix

- A first job lists the targets: the namespaces under `src/`, less those with `:mutate/skip`, as a run with no target
  finds them.
- A matrix job runs each target in its own job, in parallel, with its own baseline and a limit of 2 hours.
- A last job merges the EDN reports into one job summary and one artifact, `nightly-reports`.
- The summary script reads one report or several.

The run then takes about as long as its slowest target, and a target that slows down fails by name.

### Acceptance checks

- [ ] A manual start runs one job per target and one summary job.
- [ ] The summary lists every target, as the one-job summary did.
- [ ] A survivor or an early stop in one target fails its job and the run.
- [ ] A night with no change on `main` still skips the run.
- [ ] CLAUDE.md and the guide describe the new nightly.

### Origin

The nightly of 2026-12-18 timed out at 4 hours. Oleg asked for more parallel work instead of a higher limit.

<!-- SECTION:DESCRIPTION:END -->
