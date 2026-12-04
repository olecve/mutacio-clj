---
id: MC-0079
title: "Run the fast tests of a mutant first, and show what the slow ones cost"
status: Idea
labels: ["run", "report"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A consumer project timed each test namespace once in a warm JVM, twice (2026-12-04). The numbers are inflated by load,
but the ranking was stable:

- 51 test namespaces take about 115 to 125 s.
- 4 namespaces run the command line in a JVM of their own, with `java -cp … clojure.main -m …`. Their 9 tests take 55 to
  70% of the total: one namespace with 4 tests takes 34 to 47 s, one with 3 tests 28 to 38 s, the other two 2 to 5 s.
- The next slowest is an in-process namespace with 42 tests at 13 to 19 s. Unit test namespaces take 0.3 to 6 s.

A mutant lives only in the runner's JVM. A JVM that a test starts loads the original source from disk, so what runs in
it cannot see the mutant. Such a test can still kill a mutant through what it does in-process, such as building the
arguments or reading the result. When the mutant is in a shared function, such as a reader that nearly every test calls,
the baseline maps these tests to it, and every mutant that survives the fast tests pays 30 to 70 s more.

`run/run-tests` runs the selected tests in name order and stops at the first failure. So where a slow test sits in that
order decides whether a mutant that a fast test kills still pays for it.

### Idea

1. Run the selected tests of each mutant from the fastest to the slowest, by the times the baseline recorded (MC-0058).
   A mutant that a fast test kills then never runs a slow one. This needs no marker and no detection, and it helps every
   slow test, not only the ones that start a JVM. Keep the order the same from run to run for equal times.
2. Report, for each test namespace, how much of the baseline time it took, so a project sees where the time goes.
3. Later, if 1 is not enough: find the tests that start a process during the baseline, for example by comparing
   `ProcessHandle/current` children before and after each test, and say so in the report. Or let a project mark a test
   namespace in its `ns` form, as `:mutate/skip` marks a target.

### Questions

- Whether the order can change a result: a test that only passes after another test wrote state. `-a` exists for that
  case today; the order must not break a run that passed with name order.
- Skipping a test that starts a JVM is not safe: its in-process part can kill a mutant. Only run it later.
- A short-lived child process can end before the check after the test sees it, so detection by children can miss it.

<!-- SECTION:DESCRIPTION:END -->
