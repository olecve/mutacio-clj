---
id: MC-0112
title: "Run the tests most likely to catch a mutant first"
status: Next
labels: ["run", "speed"]
priority: medium
dependencies: ["MC-0111"]
created_date: "2026-12-17"
updated_date: "2026-12-22"
references: ["https://github.com/olecve/mutacio-clj/pull/72"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The tests of a definition run in two stages (ADR 0017). The first holds about one second of the fastest tests. When a
mutant passes it, the runner checks all the other tests on the normal code before it tries any of them on the mutant.

For `absolute-classpath` in `mutacio.main`, 71 tests are selected, and two of them catch all four mutants. Its plan
checks took 8.0 minutes in the nightly run of 2026-12-16, and the definition took 9.4 minutes in the next one.

### Fix

1. Use more stages, such as 1 s, 10 s, 60 s and the rest, by baseline times. Check a stage on the normal code only when
   a mutant passed all the stages before it.
2. Then, as a separate step, start with the test that caught the same mutant in an earlier run. Nightly starts with no
   cache, so it needs the killers of the last run, such as from its report. MC-0083 looks at stored times.

A failure still counts only when the same test passed on the normal code first. A mutant that no test catches still runs
every test.

Wait for the trace of MC-0111. It shows how much time the second stage takes, and why `regex?` took 11 minutes with two
tests. Drop this task if the second stage is a small part. The stages change ADR 0017, so they need a new record.

### Acceptance checks

- [ ] The outcomes of a full run are the same before and after, for every mutant.
- [x] A mutant caught in a middle stage does not start the check of a later stage.
- [x] A survivor pays no more than today, apart from the repeated earlier stages, and the report shows that cost.
- [ ] A missing, renamed or failing earlier killer changes the order only, never an outcome.
- [ ] Two nightly runs, before and after, show the gain in the plan check time.

### Progress

- 2026-12-22: step 1 merged in [PR 72](https://github.com/olecve/mutacio-clj/pull/72), as
  [ADR 0020](../../docs/adr/0020-check-a-definitions-tests-in-more-stages.md) decides: stages at 1, 10, 60 and 180
  seconds, then the rest. Open: the nightly before and after, with outcomes compared by mutant ID, and step 2.

### Origin

Oleg's idea to set priorities for what runs when, 2026-12-17.

<!-- SECTION:DESCRIPTION:END -->
