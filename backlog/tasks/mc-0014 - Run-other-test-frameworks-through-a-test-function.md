---
id: MC-0014
title: "Run other test frameworks through a test function"
status: Idea
labels: ["run"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner runs `clojure.test` only.

### Why

mutant-test takes a test function, and mutator and clj-mutate take a test command. A project that uses Speclj or kaocha
could then use the runner.

### Fix

Accept a function that runs a list of tests and returns pass, fail or error, with `clojure.test` as the default.

### Notes

Test selection records calls per `clojure.test` var, so another framework needs its own way to name a test.

<!-- SECTION:DESCRIPTION:END -->
