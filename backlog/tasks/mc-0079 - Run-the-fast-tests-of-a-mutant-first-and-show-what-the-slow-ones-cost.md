---
id: MC-0079
title: "Run the fast tests of a mutant first, and show what the slow ones cost"
status: Done
labels: ["run", "report"]
created_date: "2026-12-04"
updated_date: "2026-12-07"
references:
  - https://github.com/olecve/mutacio-clj/pull/34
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

- Agreed: order namespaces by the sum of their selected tests' baseline times, then tests within each namespace by time.
  Break ties by name. A test with no time goes last within its namespace and adds nothing to its total.
- The unmutated plan check uses this same order and keeps the existing fallback to all tests when a selected plan fails.
  Test selection, `test-ns-hook` behavior and timeout rules stay the same.
- `-a`, and a plan that runs every test, run each namespace through `clojure.test/run-tests` as before. Ordering them
  skipped the plan check, the once-fixtures of namespaces with no tests, and the counters of each namespace (review
  round 1).
- `run-tests` calls `test-vars` once for each namespace group, since `test-vars` regroups in a hash map and loses the
  order of more than eight namespaces.
- Skipping a test that starts a JVM is not safe: its in-process part can kill a mutant. Only run it later.
- A short-lived child process can end before the check after the test sees it, so detection by children can miss it.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- Parts 1 and 2: order mutant tests by baseline time, with namespace groups kept together for once-fixtures.
- After the baseline, print up to five slowest test namespaces and their shares of the full baseline time. Write all
  namespace test times in milliseconds to the EDN report under `:test-namespace-ms`. Fixture time and setup outside
  tests are excluded. A run with no baseline has an empty map.
- Document the order, the reason and where to find slow namespaces. Cache keys already hash the runner's sources; stored
  test lists need no format change.
- Part 3 stays open as later work: detect tests that start a process, or add a project marker. Such tests still run.

## Verification

- Six new tests cover early kills, namespace totals, test times, name ties, once-fixtures, missing times, `-a`, the
  unmutated plan check, and console and EDN timing output. Fixed timing records keep the tests short and stable.
- All six fail against main's source: 17 assertion failures, no errors. The changed source passes them.
- On main, the early-kill and `-a` tests run the slow namespace first. The plan order uses names instead of times, and
  the untimed test precedes the timed one. The console and EDN have no namespace times, and the timing printer is
  absent. The proof uses main's three source files in a temporary classpath overlay, without changing branches.
- `clojure -M:test`: 480 tests, 1,770 assertions, zero failures or errors.
- `clojure -M:cljfmt check src test test-projects`: passed. `clojure -M:clj-kondo --lint src test test-projects`: zero
  errors and zero warnings. Prettier 3.9.9: all Markdown files pass.
- Fresh mutation checks with each namespace's own tests killed all 36 mutants: `main/shared-baseline` 15/15,
  `main/mutate-source` 17/17 and `report/print-test-times` 4/4. Zero survivors, unviable mutants or timeouts. No
  all-tests mutation run was needed. `run` has `:mutate/skip`. The commands used `nice`; the sandbox rejected its
  priority change for the main run, which still completed. Deleted `.mutate-cache/` after the checks.
