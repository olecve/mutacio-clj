---
id: MC-0115
title: "Find why stuck mutants in main cost an hour"
status: Next
labels: ["run", "speed"]
dependencies: ["MC-0114"]
created_date: "2026-12-18"
updated_date: "2026-12-18"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

In the nightly run of 2026-12-17, `mutacio.main` took 98 min. Its mutants' own test time adds up to 2 min, and its plan
checks to under 1 min. Three mutants got stuck, and the target ran in 4 JVMs:

| JVM | Started by     | Time                                        |
| --- | -------------- | ------------------------------------------- |
| 1   | the run        | 36 min, with the shared baseline of 9.5 min |
| 2   | a stuck mutant | 58 min                                      |
| 3   | a stuck mutant | 0.3 min                                     |
| 4   | a stuck mutant | 3 min                                       |

The stuck mutants were `mutate/796:48/if->if-not`, `run-cli/1395:13/if->if-not` and `run-cli/1395:17/or->and`.

### Fix

Read the trace of a nightly run with MC-0114 to find what each JVM waits on, then fix that wait. A likely cause is a
test timeout of a stuck mutant at its full real-run value.

### Acceptance checks

- [ ] The cause is named, with the trace that shows it.
- [ ] `mutacio.main` takes under 30 min in the nightly, or a task says why it cannot.

### Origin

Found while looking at the nightly time out on 2026-12-18.

<!-- SECTION:DESCRIPTION:END -->
