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

### Finding from the first nightly run

The first nightly run (2026-12-07, 53 min, 783 mutants) shows that the time of the mutants is a small part of the time
of a target. `:ms` covers loading the mutant, its tests and putting the original back:

| Target             | Mutants | Sum of `:ms` | Target time |
| ------------------ | ------- | ------------ | ----------- |
| `mutacio.forms`    | 195     | 2 s          | 1013 s      |
| `mutacio.main`     | 211     | 158 s        | 1043 s      |
| `mutacio.report`   | 108     | 1 s          | 452 s       |
| `mutacio.parser`   | 25      | 0 s          | 316 s       |
| `mutacio.progress` | 15      | 0 s          | 119 s       |

The shared baseline took 115 s. The rest is outside `:ms`. Candidates: the plan check, which runs the selected tests of
each definition once without a mutation, the preparation of the scope, and the cache writes. So the slowest definitions
in the job summary rank the small part of the time.

First:

- Record the time of the plan check of each definition, and the time to prepare each target, in the EDN report.
- Find what takes the rest of each target's time, before any change to make it faster.
- Then decide which times the ideas below should use.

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
