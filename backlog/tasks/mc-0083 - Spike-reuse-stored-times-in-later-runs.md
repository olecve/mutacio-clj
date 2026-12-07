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

## Implementation

The first step records three times in each target's EDN report, in whole milliseconds:

- `:plan-ms` maps definition names to the time of their selected tests' check without a mutation. A definition has no
  entry when no check ran, including when every outcome came from the cache. With no checks, the key is absent. A check
  that fails or gets stuck still has its time.
- `:prepare-ms` covers reading the source and building the scope and cache data. A direct call with source text already
  supplied times only the preparation of that text.
- `:load-ms` covers the runner's `require` of the target namespace, including its dependencies. A namespace already
  loaded can take zero milliseconds. A direct call that does not load it has no key.

The console and page use the same fields as before. The cache stores none of these times. Three tests run small test
projects through the runner: plan times per definition, no plan times when every outcome is reused, and preparation and
load times in a target report. All three fail with main's source: the first two have no plan-time entries, and the third
has no preparation or load times.

For a small real run, `test-projects/plan-timing/` was copied to a temporary directory, with this runner on its
classpath. The command was `clojure -M:mutate mutacio.fixtures.target -t mutacio.fixtures.target-test -r run.edn`. Its
test checks two definitions, then waits 100 ms. All six mutants fail before that wait.

| Measurement            | First run | All outcomes reused |
| ---------------------- | --------- | ------------------- |
| `positive?` plan check | 106 ms    | absent              |
| `negative?` plan check | 102 ms    | absent              |
| Sum of mutant `:ms`    | 30 ms     | absent              |
| `:prepare-ms`          | 56 ms     | 62 ms               |
| `:load-ms`             | 4 ms      | 3 ms                |
| `:baseline-ms`         | 113 ms    | absent              |
| Target `:duration-ms`  | 263 ms    | 2 ms                |

The plan checks are the largest measured cost here: 208 ms, or 79% of the target's 263 ms. The target's duration starts
after loading, preparation and the shared baseline, so those three times are separate. The remaining 25 ms of the
target's duration is outside plan checks and mutant times. This shows how plan checks can dominate a small run; it does
not establish the cause of the nightly run's times. The spike stays Idea. Decisions about reusing stored times remain
open.
