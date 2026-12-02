---
id: MC-0052
title: "Mutation-test our own code with one command"
status: Done
labels: ["tests"]
created_date: "2026-12-01"
updated_date: "2026-12-02"
references:
  - https://github.com/olecve/mutacio-clj/pull/13
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner takes one target namespace per run. To check all of our own code, a person must know which namespaces are
safe to mutate (MC-0024) and run each one by hand.

### Fix

`bin/mutate-self` runs the runner on each namespace that is safe to mutate, against every test: `apply`, `error`,
`forms`, `html`, `main`, `parser`, `progress` and `report`. Extra options, such as `--fresh`, go to each run. It exits 1
when any run has a survivor or fails. MC-0006 is to replace it with several targets in the runner.

<!-- SECTION:DESCRIPTION:END -->
