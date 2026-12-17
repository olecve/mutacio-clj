---
id: MC-0110
title: "Show one result when a run goes on after a stuck mutant"
status: Next
labels: ["report", "run"]
priority: medium
dependencies: []
created_date: "2026-12-17"
updated_date: "2026-12-17"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A stuck mutant ends its JVM, and a new JVM runs the rest. The first JVM still prints its full summary, with the counts,
the survivors and "Stopped early". Then the new JVM prints the real one. Through `tail` or a search, the first summary
reads like the final result:

```text
39 mutants: 37 killed, ...
Stopped early: the tests of the mutant at 537:8 or still run after the timeout, ...
...
53 mutants: 51 killed, ...
```

A run with three stuck mutants prints four summaries. The mutation check of PR 60 did this too, and its log was hard to
read.

The line that compares with the last run is also unclear: `0 new, 0 still open, 7 not run then`.

### Fix

- When a new JVM goes on after a stuck mutant, do not print the summary of the JVM that stopped. Print one line instead,
  such as `The mutant at 537:8 is stuck. Its loop counts as caught. Going on in a new JVM with 14 mutants.`
- Print the full summary once, at the end. Keep the summary and "Stopped early" for a run that really stops, such as a
  stuck plan, a changed file, the restart limit or no progress.
- Say what "not run then" means in plain words, such as `7 open now were not run last time`. Change the console, the
  page and the reference together.
- Keep the EDN report as it is.

### Acceptance checks

- [ ] A run with one stuck mutant, and one with two, print one summary each, and it covers all mutants.
- [ ] The line for each stuck mutant names its place and says that the run goes on.
- [ ] A run that stops at the restart limit or makes no progress prints its summary and the reason.
- [ ] The new wording of the comparison is the same in the console, the page and the reference.

### Origin

Feedback on v0.1.8 from cljs-patrol, 2026-12-17.

<!-- SECTION:DESCRIPTION:END -->
