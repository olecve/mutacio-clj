---
id: MC-0047
title: "Kill the surviving mutants of html"
status: Done
labels: ["tests"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/8
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

Part of MC-0043. Survivors in `string-open-after`: `0 -> 1` (115:12), `2 -> 3` (120:24), `inc -> dec` (122:30), and
`inc -> dec` (121:20), whose loop never ended, so the run stopped there.

`string-open-after` is now a `reduce` over the line, so it ends under any mutant, with the same results: 111,974 inputs
matched the old code. New tests in `html_test.clj`: `context-rows-read-strings-that-start-in-column-one`,
`context-rows-read-a-quote-after-an-escaped-backslash` and `context-rows-read-a-semicolon-inside-a-string`. Each fails
with its mutant applied to the old code. A fresh run kills 176 of 176, with 3 skipped as before.

<!-- SECTION:DESCRIPTION:END -->
