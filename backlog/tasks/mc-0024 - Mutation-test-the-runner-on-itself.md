---
id: MC-0024
title: "Mutation-test the runner on itself"
status: Idea
labels: ["ci"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Nobody runs the runner on its own code. A run on `mutacio.report` with `-d format-percent` works: 2 mutants, both
killed, in about 15 s.

### Why

The rule "every branch needs a test that fails when it breaks" holds for this repository too.

### Fix

- Run the namespaces the runner uses only before or after the mutation loop: `report`, `html`, `parser` and most of
  `forms`.
- Add a CI step with `-s origin/main` on those namespaces, first as a report that never fails the build.
- Find a safe way for `run`, `cache`, `guard`, `git` and the loop in `main`: the runner calls them while a mutant is
  loaded, so a mutant there can break the runner itself.

### Notes

A worker JVM that runs the copy under test (MC-0010) would make the risky namespaces safe. MC-0025 makes the command
short.

<!-- SECTION:DESCRIPTION:END -->
