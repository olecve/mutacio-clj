---
id: MC-0096
title: "Count every JVM of a target in its time"
status: Next
labels: ["report"]
created_date: "2026-12-10"
updated_date: "2026-12-10"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When a stuck mutant makes a target go on in a new JVM (ADR 0016), the target's report comes from its last JVM, and so
does its `:duration-ms`. In the nightly run of 2026-12-08, `mutacio.main` started 4 new JVMs and the whole run took 4337
s, but the table "Where the time went" showed `mutacio.main` at 1 s. Each new JVM ran its own baseline, about 6 minutes,
and none of that time shows. This breaks the rule in `CLAUDE.md` that each phase of a run records its time.

### Fix

- A target's `:duration-ms` covers every JVM it ran in: the command's JVM up to the handoff, and each new JVM.
- The report says how long each JVM took, such as `:jvm-ms`, a vector in run order, and each new JVM's baseline time.
- The table "Where the time went" of `.github/scripts/mutation_summary.clj` gets a column for the time of new JVMs, so a
  run like this one shows where its hour went.
- The same for `--jvm-per-target`, where each target runs in a child already.

### Notes

MC-0074 (an incremental baseline) makes a new JVM's baseline short when the code did not change, which cuts most of this
time. This task makes the time visible, whatever it is.

<!-- SECTION:DESCRIPTION:END -->
