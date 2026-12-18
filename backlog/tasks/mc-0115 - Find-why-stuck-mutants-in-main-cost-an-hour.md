---
id: MC-0115
title: "Find why stuck mutants in main cost an hour"
status: Done
labels: ["run", "speed"]
dependencies: ["MC-0114"]
created_date: "2026-12-18"
updated_date: "2026-12-18"
references: ["https://github.com/olecve/mutacio-clj/actions/runs/50311274957"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

In the nightly run of 2026-12-17, `mutacio.main` took 98 min, in 4 JVMs after 3 stuck mutants. Its mutants' own test
time added up to 2 min. The question was what the JVMs after a stuck mutant wait on.

### Answer

They do not wait. The first parallel nightly, run 50311274957 of 2026-12-18, has a trace. `mutacio.main` took 71 min,
with one stuck mutant and 2 JVMs. Only 16 s of it is not explained by a step. The second JVM ran the rest of the work.
The time goes to plan checks, which run all selected tests of a definition on the normal code:

| Definition           | Plan checks | Mutants |
| -------------------- | ----------- | ------- |
| `absolute-classpath` | 418 s       | 119 s   |
| `jvm-options`        | 361 s       | 162 s   |
| `counted`            | 175 s       | 108 s   |

The slowest of those tests are end-to-end tests such as `stuck-mutants-stop-a-target-after-five-new-jvms`, 31 s each.
The report of 2026-12-17 had no trace, and its plan times for `mutacio.main` add up to under 1 min, so they did not
explain the total.

MC-0112 targets this time. No fix in this task.

<!-- SECTION:DESCRIPTION:END -->
