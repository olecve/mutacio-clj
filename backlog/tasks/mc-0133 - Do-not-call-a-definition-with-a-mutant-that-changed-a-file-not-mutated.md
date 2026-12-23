---
id: MC-0133
title: "Do not call a definition with a mutant that changed a file not mutated"
status: Idea
labels: ["report", "bug"]
priority: medium
dependencies: []
created_date: "2026-12-23"
updated_date: "2026-12-23"
references: ["https://github.com/olecve/mutacio-clj/pull/76"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A mutant whose tests change a file gets no outcome. `run-batch` in `src/mutacio/run.clj` leaves it out of both
`:results` and `:unreached`. `summarize` in `src/mutacio/report.clj` (about lines 214 to 218) lists a definition in
scope as `:not-mutated` when it has no result and no unreached mutant. So when the only mutant of a definition changes a
file, the report says "Not mutated, no operator applies" for the definition that the stop message names.

A changed file has done this since the guard came. PR 76 adds one more way to reach it: a stuck later check after a
mutant that changed a file.

### Evidence

The astra review of PR 76 reproduced it with a definition that has one body mutant.

### Fix

Track the definitions that had selected mutants apart from their outcomes and unreached mutants, and leave them out of
`:not-mutated`. Or list the mutant that changed a file in the report, apart from the counted outcomes.

### Acceptance checks

- [ ] A test: the only mutant of a definition changes a file, and the summary does not list the definition as not
      mutated.

### Origin

The astra review of PR 76, 2026-12-23.

<!-- SECTION:DESCRIPTION:END -->
