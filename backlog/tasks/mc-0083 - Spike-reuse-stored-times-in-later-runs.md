---
id: MC-0083
title: "Spike: reuse stored times in later runs"
status: Idea
labels: ["run", "cache", "spike"]
created_date: "2026-12-07"
updated_date: "2026-12-07"
references: []
dependencies: ["MC-0082"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Question

After MC-0082, each run stores the time of each mutant, the baseline and each test and test namespace in its EDN report.
Can a later run use these times, and what does it gain?

### What to try

- Skip the baseline when the record of test calls and the test times still hold (MC-0074), and measure the time saved on
  a rerun after a small edit.
- Use the times of each mutant from an earlier run to spread mutants over workers by cost (milestone `m-0`, ADR 0011),
  and compare with an estimate from the test times of the current baseline.
- Use earlier times to set timeouts or to run slow mutants first or last.

### Output

A short note in this task with the numbers, and for each idea: keep, drop, or a task of its own. Code from the spike is
not merged as it is.

<!-- SECTION:DESCRIPTION:END -->
