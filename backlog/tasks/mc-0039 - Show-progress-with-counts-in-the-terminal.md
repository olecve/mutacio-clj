---
id: MC-0039
title: "Show progress with counts in the terminal"
status: Done
labels: ["report", "docs"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/5
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A run prints one header line, then nothing during the baseline, then one character per mutant with no count:
`..S.NNN......`. A user cannot see how many tests run, how long the baseline took, how far the run is, or what the
characters mean. With no `-t`, the header lists every test namespace, which gets long.

### Why

A long run needs to show that it is working and how much is left. The characters are documented nowhere: `.` killed, `S`
survived, `N` no coverage, `T` timed out, `U` did not compile (`src/mutacio/run.clj:383`).

### Fix

```text
Baseline: 247 tests in 10 namespaces, to record which tests call each function …
Baseline passed in 9.9 s. 29 mutants in 4 definitions, timeout 15 s.

test-namespaces       ..S.              3/4 killed
regex?                NNN               0/3 killed, 3 no coverage
usage-errors          ................  16/16 killed
run-test-namespaces   ......            6/6 killed   [29/29]

. killed  S survived  N no coverage  T timed out  U did not compile
```

- Say what the baseline does, and how long it took, with the number of tests and namespaces.
- One line per definition: its name, its characters, and its counts when it ends, with `[done/total]` for the run.
- A legend for the characters.
- Count the test namespaces in the header instead of listing them. The EDN report and the HTML page still name them.

### Docs

- Explain the progress line and its characters in the guide.

### Notes

Keep the output plain text with no terminal codes, so CI logs stay readable.

<!-- SECTION:DESCRIPTION:END -->
