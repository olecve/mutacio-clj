---
id: MC-0132
title: "Say what the time column of the page counts"
status: Idea
labels: ["html", "docs"]
priority: low
dependencies: []
created_date: "2026-12-23"
updated_date: "2026-12-23"
references: ["https://github.com/olecve/mutacio-clj/pull/75"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The function table of the page (`src/mutacio/html.clj`, about line 292) and `docs/reference.md` say the time column sums
the times of the mutants that ran. It sums only mutants with an outcome. A definition with a 10 ms finished mutant and a
40 ms unfinished one shows 10 ms. The EDN report keeps unfinished time only per target, in `:unfinished-ms`.

### Fix

Say that the column covers mutants with an outcome, or keep unfinished time by definition and add it to the column.

### Acceptance checks

- [ ] The page and the reference agree on what the column counts, and a page test checks it.

### Origin

The astra review of PR 75, 2026-12-23.

<!-- SECTION:DESCRIPTION:END -->
