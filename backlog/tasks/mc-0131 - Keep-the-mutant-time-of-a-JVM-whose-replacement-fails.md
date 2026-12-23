---
id: MC-0131
title: "Keep the mutant time of a JVM whose replacement fails"
status: Idea
labels: ["report", "timing"]
priority: medium
dependencies: []
created_date: "2026-12-23"
updated_date: "2026-12-23"
references: ["https://github.com/olecve/mutacio-clj/pull/75"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`merge-run-times` in `src/mutacio/report.clj` (about lines 110 to 116) carries an earlier attempt's mutant times only to
mutants with the same id in the last attempt. When the replacement JVM after a stuck mutant fails its baseline, the last
attempt has no mutants, so the earlier times are lost. The combined `:duration-ms` keeps both JVMs, so the nightly's
"Where the time went" puts the lost time under "Other".

### Evidence

The astra review of PR 75 reproduced it: a stuck mutant that took 6 seconds, then a replacement JVM whose baseline
failed, gave 0 seconds under "Mutants".

### Fix

Keep the earlier times whose ids have no outcome in the last attempt in a separate total, and add it to "Mutants",
without new outcomes and without counting a matching id twice.

### Acceptance checks

- [ ] A test of a stuck attempt followed by a failed baseline keeps the stuck attempt's mutant time.

### Origin

The astra review of PR 75, 2026-12-23.

<!-- SECTION:DESCRIPTION:END -->
