---
id: MC-0025
title: "Run every test namespace when no -t is given"
status: Done
labels: ["cli"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references:
  - https://github.com/olecve/mutacio-clj/pull/1
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Each run needs one `-t` for each test namespace. A target that the end-to-end tests also exercise needs all of them,
such as ten `-t` options in this repository.

### Why

A short command is easier to remember and to put in CI. cognitect's test-runner finds the test namespaces by itself.

### Fix

With no `-t`, run every namespace whose name ends in `-test` in the `test` folder, as cognitect's test-runner does. Add
`-r REGEX` to pick test namespaces by name, and keep `-t` for exact names:

```bash
clojure -M:test:mutate my.app.core              # every test namespace
clojure -M:test:mutate my.app.core -r 'my.app.*' # test namespaces whose names match
```

### Notes

Test selection still runs only the tests that call each function, so more namespaces cost only the baseline run. MC-0006
(several targets in one command) can reuse this.

<!-- SECTION:DESCRIPTION:END -->
