---
id: MC-0125
title: "Keep the selected tests of a definition whose later check got stuck"
status: Idea
labels: ["run", "report"]
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-22"
references: ["https://github.com/olecve/mutacio-clj/pull/72"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When a later plan check of a definition gets stuck, `next-test-plan` in `src/mutacio/run.clj` stores `{:kind :stuck}` as
its plan, and the selected tests are lost. `summarize` in `src/mutacio/report.clj` turns every plan that is not
`:subset` into `:tests :every`. So a definition whose first mutant died in stage 1, and whose next mutant reached a
stage whose check looped, reports that every test ran, though no fallback to every test took place.

The third review round of PR 72 reproduced it in memory: one summary held both `:tests :every` for the definition and
`:tests-run {"f" :stuck}`. The two-stage plan on `main` dropped the selected plan on a stuck full check in the same way.

### Fix

Keep the selected tests apart from the stuck decision, and let `summarize` tell `:stuck` from `:every`.

### Acceptance checks

- [ ] A regression test with a killed mutant before a stuck later check fails without the fix.
- [ ] The report lists the selected tests and the stuck check, not every test.

### Origin

The third review round of PR 72, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
