---
id: MC-0041
title: "Keep test fixtures in small test projects, not strings"
status: Done
labels: ["tests"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/4
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The tests built their target and test namespaces from strings, such as `fixtures/target-source` and the code passed to
`fixtures/with-target`. Code in a string has no highlighting, no lint and no formatting, and the escaped quotes and `\n`
make it easy to get wrong when a fixture changes.

### Fix

Each scenario is a small project under `test-projects/<scenario>/`, with `src/` and `test/` folders whose namespace
names match their paths, such as `src/mutacio/fixtures/target.clj` and `test/mutacio/fixtures/target_test.clj`. A test
reads the files and loads them with `run/load-text`, through `fixtures/with-project`, `fixtures/target-of` and
`fixtures/tests-of`, so mutants are still made from the file's text. A test that needs a path at run time, such as a
folder its code writes into, has a string literal placeholder such as `"{{root}}"` in the file, and the test fills it.

These stay inline, since the input next to its assertion is clearer: the snippets that a test reads as input for
operators or skip markers (`forms_test`, `apply_test`, `cache_test`, the report input in `html_test`), plain file
contents in `guard_test` and `git_test`, one-form additions that a test loads while it runs, such as
`(run/load-text … "(deftest broken (is (= 1 2)))")`, and small edits of a project's text with `str/replace`.

The test projects follow the same formatting and lint as our own code: cljfmt and clj-kondo check `test-projects`, in CI
and in `CLAUDE.md`. The projects share namespace names, so one clj-kondo run mixes their vars and imports up.
`.clj-kondo/config.edn` turns off `:unresolved-var` and `:unused-import` for the `mutacio.fixtures.*` namespaces only.

### Follow-up

A few real CLI runs in a subprocess, `clojure -M:mutate` inside a copy of a test project, would test the whole path: the
command line, test discovery, the cache, the guard and `-s` with git. They are slow, so keep them to a handful.

### Notes

Raised while reviewing MC-0027, whose new tests followed the string style of the rest.

<!-- SECTION:DESCRIPTION:END -->
