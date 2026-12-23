---
id: MC-0130
title: "Call unfinished mutants unfinished on the page"
status: Idea
labels: ["html"]
priority: low
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-22"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`src/mutacio/html.clj` (about lines 402, 489 and 511 to 515) says an unreached mutant "did not run". When the run stops
on a restore error after a mutant passed some stages, that mutant did run, and is unreached only because it has no
outcome. When no mutant finished, the page can also say that nothing in scope could be changed.

### Fix

Call unreached mutants unfinished, and give a stopped run with no finished outcome its own message.

### Acceptance checks

- [ ] A page test of a run that stopped on its first mutant checks both messages.

### Origin

The astra review of the MC-0126 change, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
