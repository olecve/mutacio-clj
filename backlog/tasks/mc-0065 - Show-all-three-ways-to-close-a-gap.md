---
id: MC-0065
title: "Show all three ways to close a gap"
status: Done
labels: ["report", "docs"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references:
  - https://github.com/olecve/mutacio-clj/pull/19
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The README, the guide and the page offer one way to close a gap: write a test. A skip marker is the other choice. But a
planted bug that no test catches can also show code that is not needed, or that is written so that two versions behave
the same. Then the better fix is a change to the code, not a test. A study by Google, "Please fix this mutant", which
the page cites, found that developers often resolve a surviving mutant by a change of the code.

### Fix

The README, the guide and the page name three ways, by what the code is for:

- The behavior matters: add or sharpen a test that fails with the planted bug.
- The behavior does not matter: make the code simpler, or remove it.
- The two can never differ: write the code so they cannot, or mark the planted bug with a skip marker when the code must
  stay.

They also say that a test that did not fail does not tell which one it is, so the choice comes from what the code is
for. The "May be harmless" note for `first` to `last` and the word list of the page say to write the code so the two
cannot differ first.

<!-- SECTION:DESCRIPTION:END -->
