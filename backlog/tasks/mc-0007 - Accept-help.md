---
id: MC-0007
title: "Accept --help"
status: Done
labels: ["cli"]
created_date: "2026-11-28"
updated_date: "2026-12-05"
references:
  - https://github.com/olecve/mutacio-clj/pull/31
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`--help` prints "Unknown option" before the usage.

### Why

A user who tries `--help` first sees an error.

### Fix

```clojure
[nil "--help" "Print the usage and exit 0"]
```

### Notes

Exit 0 with the usage, as other tools do. Also `-h`.

Reported again from a run of v0.1.5 on a consumer project, 2026-12-04: `--help` prints `Unknown option: "--help"` before
the usage text.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

`-h` and `--help` print only the usage and option summary, then return 0. Help takes priority over every other argument,
before option validation, test search, target loading or the applied-mutant check. The reference lists both forms.

## Verification

Six separate `run-cli` tests cover both forms, a target with run options, conflicting options, an unknown option and a
missing option value. All six fail against main's unchanged source: 35 failures in 42 assertions, with no errors.

All checks pass: 453 tests with 1,622 assertions, Clojure formatting, lint with zero errors or warnings, and Prettier
3.9.9 over every Markdown file.

A fresh mutation run of `cli-options` and `run-cli` against `mutacio.main-test` kills all 19 mutants: 4 in `cli-options`
and 15 in `run-cli`. `usage` has no operator that applies.
