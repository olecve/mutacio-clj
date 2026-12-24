---
id: MC-0148
title: "Keep stop messages in one summary table row"
status: Idea
labels: ["ci"]
priority: low
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/81"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`.github/scripts/mutation_summary.clj` (about lines 96 to 99) prints a stop message inside a Markdown table as it is. A
message with a line break, as the file stops have, splits the row, and a `|` adds columns.

### Evidence

The astra review of PR 81 reproduced it. It was there before PR 81.

### Fix

Escape `|` and turn line breaks into `<br>` in table cells.

### Acceptance checks

- [ ] A test: a stop message with a line break and a `|` stays in one row with the right columns.

### Origin

The astra review of PR 81, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
