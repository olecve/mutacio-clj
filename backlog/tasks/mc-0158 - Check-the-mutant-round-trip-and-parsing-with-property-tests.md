---
id: MC-0158
title: "Check the mutant round trip and parsing with property tests"
status: Idea
labels: ["test"]
priority: low
dependencies: []
created_date: "2026-12-28"
updated_date: "2026-12-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Some facts of mutacio must hold for any source form, but example tests check them only for the forms they name:

- applying a mutant and undoing it gives the file back byte for byte;
- every mutant of a form that parses also parses.

### Fix

Add `org.clojure/test.check` to the test alias, write a generator of Clojure forms with comments, reader macros and odd
whitespace, and check both facts with `defspec`. Use a fixed seed and a small run count in CI.

### Acceptance checks

- [ ] A `defspec` for the round trip and one for parsing pass in CI within a few seconds.

### Origin

An idea from a project that uses mutacio and plans property tests, 2026-12-28.

<!-- SECTION:DESCRIPTION:END -->
