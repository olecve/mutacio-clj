---
id: MC-0051
title: "Show mutants that only other namespaces' tests kill"
status: Done
labels: ["report"]
created_date: "2026-11-28"
updated_date: "2026-12-01"
references:
  - https://github.com/olecve/mutacio-clj/pull/12
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A run against every test namespace counts a mutant as killed when any test fails. It does not tell a mutant that the
target's own test namespace kills from one that only an end-to-end test kills. To find the second kind, a user must run
again with `-t` set to the target's own test namespace and compare.

### Example

`mutacio.report` against all 12 test namespaces: 86 of 86 killed. Against `mutacio.report-test` only: 82 killed, 4
survived (MC-0050). In the first run, `main_test` and `html_test` killed those 4, and nothing in the report said so.

### Why

A mutant that only a far test kills is a weak spot: the failure shows up far from its cause, and a change to that far
test can drop the kill without a warning.

### What is there

`run/run-tests` records `:killed-by`, the first test that failed, and the page shows it. It is not enough as it is:

- A run stops at the first failure, so `:killed-by` names whichever test ran first. A mutant that `main_test` killed
  first may also be killed by `report_test`.
- The text report does not show it.

### Fix

Options, to choose in the work:

- **Run the own test namespace first.** Order the selected tests so the target's own test namespace runs first, such as
  `mutacio.report-test` for `mutacio.report`. Then a `:killed-by` from another namespace means the own tests did not
  kill it. Cost: none, the run still stops at the first failure. Needs a rule for the own namespace: the target's name
  with `-test`, as `-d test-namespaces` finds them.
- **Run the own tests again for each far kill.** Exact, but costs a second test run for those mutants.

Then report those mutants in the text report and on the page, such as:

```
Killed only by the tests of other namespaces:
  116:3  body -> nil  in format-percent, by mutacio.html-test/scores-show-n-a
```

They count as killed in the score. The list is a hint, not a failure, and the exit code stays as it is.

### Notes

Found on 2026-11-28, when a run with `-t mutacio.report-test` showed survivors that a run against all tests had killed.
Related: MC-0050. A target with no own test namespace skips the list.

<!-- SECTION:DESCRIPTION:END -->
