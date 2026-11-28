---
id: MC-0041
title: "Keep test fixture namespaces in files, not strings"
status: Next
labels: ["tests"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The tests build their target and test namespaces from strings, such as `fixtures/target-source` and the code passed to
`fixtures/with-target`. Code in a string has no highlighting, no lint and no formatting, and the escaped quotes and
`\n` make it easy to get wrong when a fixture changes.

### Fix

Put each fixture namespace in a `.clj` file under a folder of its own, such as `test-fixtures/mutacio/fixtures/`. Keep
that folder off the `:test` path: many fixtures declare the same namespace, such as `mutacio.fixtures.target`, and the
test runner loads every `*-test` namespace under `test/`. A test reads the file and loads it with `run/load-text`, as
it loads the strings now, so mutants are still made from its text.

Add the folder to the cljfmt and clj-kondo commands, and to the checks in `CLAUDE.md`.

### Notes

About 120 fixture uses in `run_test.clj`, `main_test.clj`, `guard_test.clj` and `git_test.clj`. Raised while reviewing
MC-0027, whose new tests follow the string style of the rest.

<!-- SECTION:DESCRIPTION:END -->
