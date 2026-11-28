---
id: MC-0046
title: "Kill the surviving mutant of forms"
status: Done
labels: ["tests"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/8
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

Part of MC-0043. Survivor: `read-branch` `and -> or` (43:10).

Fixed by `tagged-literals-are-not-reader-conditionals` in `forms_test.clj`. A fresh run kills 178 of 182; the 4 unviable
mutants are swaps that would give the swap tables a duplicate key.

<!-- SECTION:DESCRIPTION:END -->
