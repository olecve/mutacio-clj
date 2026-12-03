---
id: MC-0067
title: "Accept known survivors in a baseline file, and fail only on new ones"
status: Idea
labels: ["report", "cli", "cache"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Agents in a consumer project run mutacio after every change, with the rule "kill every mutant or explain each survivor".
After each run, an agent writes its own note for each survivor, such as "harmless, since the filter matches at most one
item", and its own summary, and writes both again on the next run, since nothing keeps them. The check it really makes
is "is there a survivor that nobody explained yet?", but the exit code is 1 for any survivor, new or known.

What exists: each mutant has an id, such as `label/7:8/first->last`, and a place that stays when lines move above its
definition. The cache prints "Since the last run: … gaps closed, … new, … still open", and the page tags each gap "New"
or "Still open". A skip marker keeps the reason of a harmless mutant next to the code, and
[ADR 0010](../../docs/adr/0010-run-several-targets-in-one-command.md) chose that over a list outside the code.

### Fix

A baseline file, as linters have (detekt baseline, ESLint suppressions):

- A checked-in file, such as `mutate-baseline.edn`, lists the survivors that a person accepted, each by its place and
  id, with a note: why the gap is accepted.
- The run says, for example, "6 survived: 1 new, 5 in the baseline", and the page tags each gap.
- `--fail-on new` gives exit code 1 only for a survivor that is not in the baseline. `--update-baseline` writes the file
  again and keeps the notes of the entries that stay.
- A mutant that can never differ from the code stays a skip marker in the source. The baseline is for real gaps that a
  person chose to keep, so it does not stand in for a skip marker.

### Questions

- The key: the place, which stays when lines move, or the id, which a person can read. Likely both.
- An entry whose definition changed: drop it, or show it as stale.
- How the page and the EDN report show the notes.

### Origin

Feedback from agents that run mutacio-clj on a consumer project, 2026-12-03.

<!-- SECTION:DESCRIPTION:END -->
