---
id: MC-0045
title: "Kill the surviving mutants of report"
status: Done
labels: ["tests"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/8
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

Part of MC-0043. Survivors: `print-report` `if -> if-not` (214:51), `filter -> remove` (223:26), `= -> not=` (223:35),
`when -> when-not` (249:6 and 251:6); `exit-code` `0 -> 1` (259:32).

Fixed by new tests in `report_test.clj`: `report-names-the-scope-with-no-operator`,
`report-keeps-unviable-and-timed-out-mutants-apart`, `report-shows-a-note-only-when-given`,
`report-shows-why-a-run-stopped-only-when-given` and `exit-code-tells-survivors-from-a-stopped-run`. A fresh run kills
86 of 86, with 1 skipped as before.

<!-- SECTION:DESCRIPTION:END -->
