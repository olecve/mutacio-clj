---
id: MC-0049
title: "Report a test namespace target plainly"
status: Next
labels: ["report", "docs"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner can mutate a test namespace, such as one that holds a parser or a runner for its tests. With `-s main` it
mutates the changed lines of its helper functions, also inside existing ones. But the report lists every `deftest` under
"Not mutated, not a definition", one line each, such as 17 `deftest@NNN` lines. And the reference says the runner
"changes the code under test, never the tests", which reads as if a test namespace cannot be a target.

### Fix

- In the report, group the forms that are not definitions by head, with a count when a head repeats:
  `Not mutated, not a definition: 17 deftest, use-fixtures@12`. Keep the full list in the `-r` EDN report.
- When the target is also one of the loaded test namespaces, print one note: "TARGET is a test namespace: its helper
  functions are mutated, its 17 tests are not."
- Add a short section to the reference, "A test namespace as the target": its `defn` helpers are mutated and its
  `deftest` forms are not, name it with `-t` too, and use `-s main` to limit the run to the changed lines.

<!-- SECTION:DESCRIPTION:END -->
