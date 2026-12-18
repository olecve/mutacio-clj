---
id: MC-0110
title: "Show one result when a run goes on after a stuck mutant"
status: Done
labels: ["report", "run"]
priority: medium
dependencies: []
created_date: "2026-12-17"
updated_date: "2026-12-18"
references: ["https://github.com/olecve/mutacio-clj/pull/65", "https://github.com/olecve/mutacio-clj/pull/65"]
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

- [x] A run with one stuck mutant, and one with two, print one summary each, and it covers all mutants.
- [x] The line for each stuck mutant names its place and says that the run goes on.
- [x] A run that stops at the restart limit or makes no progress prints its summary and the reason.
- [x] The new wording of the comparison is the same in the console, the page and the reference.

### Origin

Feedback on v0.1.8 from cljs-patrol, 2026-12-17.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

- The parent prints each target's final summary. A child leaves that printing to its parent.
- The restart loop prints the stuck mutant id, the caught-loop note and the number left in that target.
- Keep ADR 0016's limit of five replacements, no-progress rule and final restart line.
- Keep the code's baseline reuse and timing paths. Move and rename no existing function.
- Keep EDN unchanged. Store the extra console limit reason in metadata.
- Reuse the comparison formatter already shared by the console and page. Explain every count in both guides.
- Fast tests cover both paths with one and two stuck mutants, the limit and no progress. Fake child JVMs also prove
  final stops, source context and remaining counts of zero, one and several.
- Add no test that starts a process or thread.
- Thirty-one chosen bugs each fail a named fast test. Every restore matches the saved source hashes.
- The test-project run with two stuck mutants changes from three summaries to one, with the same four outcomes.
- All three changed test namespaces pass. Formatting and lint pass.
- The comparison line keeps "0 new, 3 still open" and only replaces "not run then", such as "7 open now were not run
  last time".
- The full suite passes: 1093 tests, 0 failures.
