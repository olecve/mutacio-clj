---
id: MC-0044
title: "Kill the surviving mutants of parser"
status: Done
labels: ["tests"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/8
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

Part of MC-0043. Survivors: `sym-name` `and -> or` (9:10); `position` `0 -> 1` (49:24) and `1 -> 0` (49:26).

Fixed by a new `test/mutacio/parser_test.clj`: `sym-name-requires-a-symbol-token` and
`position-defaults-when-a-node-has-no-position`. A fresh run kills 25 of 25.

<!-- SECTION:DESCRIPTION:END -->
