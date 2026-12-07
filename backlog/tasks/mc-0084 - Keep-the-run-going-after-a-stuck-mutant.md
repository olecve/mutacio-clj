---
id: MC-0084
title: "Keep the run going after a stuck mutant"
status: Done
labels: ["run", "bug"]
priority: high
created_date: "2026-12-07"
updated_date: "2026-12-07"
references:
  - https://github.com/olecve/mutacio-clj/pull/36
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A mutant that makes a test loop forever, and that the test thread does not stop on an interrupt, stops the run with exit
code 2. Since MC-0078 this is fine for the last mutant. A stuck mutant in the middle loses the rest of the run.

On a consumer project with v0.1.5 (2026-12-07), one target with `-s REF`: mutant 19 of 118 turned a predicate around in
a loop that walks up a tree, so it recurred forever at the root. The run stopped with 17 killed, 1 survived, 1 timed out
and 99 not run, exit code 2.

The cache keeps the outcomes and the stuck mutant counts as caught, so the same command again goes on from mutant 20.
But the user must know that, and a run with several stuck mutants needs as many commands.

### Fix

Before milestone `m-0` brings worker JVMs (MC-0063 replaces a stuck worker), go on in a new JVM:

- When a mutant leaves a test thread that does not stop, count it as caught (timed out), as now, and end that JVM.
- Start a new JVM for the same target with the same options. It reuses the cache, so it runs only the mutants that are
  left.
- Do this in the parent of `--jvm-per-target`, and in a plain run by running the work in a child JVM after a stuck
  mutant. Limit the restarts, such as 5 for a target, and stop with exit code 2 after the limit.
- The summary and the EDN report say how many times the run started a new JVM and for which mutants.

### Notes

- A plain run with no stuck mutant keeps one JVM. Only a stuck mutant costs a JVM start, a load and a baseline.
- MC-0063 makes this part of the worker pool later; this task should share its rules for the limit and the report.
- Until then, the stop message already says that the next run runs the rest.

### Origin

Report from a run of v0.1.5 on a consumer project, 2026-12-07.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- Resume stuck mutants in child JVMs, with `max-target-restarts` set to 5 per target. A plain run hands all remaining
  work to children after its first stuck stop. The original JVM runs no more target code.
- Reuse the same cache and timeout outcome, including after `--fresh`. Pass the cache path to children. Crashes and file
  changes keep their stop rules. Only the last JVM supplies each target's final outcomes and exit code.
- Keep restart ids in `:restarts` in each target report, including combined reports. Print one short restart line per
  affected target. Remove an older report write that the final write made redundant.
- [ADR 0016](../../docs/adr/0016-keep-a-run-going-after-a-stuck-mutant.md) records the decision. It replaces the stop
  rule of ADR 0010, which is now partially superseded by ADR 0015 and ADR 0016.
- A stuck plan starts no new JVM: its tests loop with no mutation, so they would loop in the new JVM too, and the cache
  has no outcome for it.
- Keep the plain run's guard reference from its own baseline. Check it before the first new JVM, after each new JVM
  ends, and before the next target starts. A change stops the run with `:files-changed` and exit 2. Keep report and page
  paths in the guard. Skip only the cache folder and the paths skipped before this task. In `--jvm-per-target`, the
  stuck thread ends with its JVM before the next starts, so no parent guard is needed.
- Keep a stuck mutant's restore error in its result and summary. Start no new JVM after that error and exit with 2.
- Stop the target when two JVMs in a row get stuck on the same mutant id. Name it and say the run made no progress, such
  as when the cache could not be written. Exit with 2.
- Only the command's JVM writes user reports and pages, once from each final summary. Children write EDN reports in the
  cache folder and get no `--html`. After a plain handoff, defer user files until the run ends. Use the final summary
  for the page too, including a file-change stop after a child ends. Carry the source and page context in the internal
  child report. Keep it out of user reports. The command's JVM writes every target's files when the whole run ends
  (review round 3), so an earlier target's page cannot change a later target's cache key.
- Revert the guard path canonicalization. The report exclusions no longer need it.
- Update the guide and reference. Accepted ADR 0010 states the old stop behavior as a decision; leave it unchanged.

## Verification

- `clojure -M:test`: 506 tests, 1,972 assertions, no failures or errors.
- The initial five real-JVM regression scenarios cover both modes, the five-restart limit, file changes and a final loop
  before a later target. They fail on an exported copy of main's source: 37 failed assertions out of 52, no errors. The
  four requested scenarios account for 29 failed assertions. Main's file-change behavior already stops correctly; that
  scenario fails because its report lacks the new empty `:restarts` vector.
- `clojure -M:cljfmt check src test test-projects`: passed. `clojure -M:clj-kondo --lint src test test-projects`: zero
  errors and warnings. `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed with the requested Node PATH.
- Before round 1, mutation checks against `mutacio.main-test` killed all 96 mutants of the nine changed definitions: 59
  in the first fresh pass and 37 in the final fresh pass. The all-tests check ran only `mutate-in-child`, the definition
  with a survivor. It confirmed the redundant write; after removal, its own tests killed all 9 mutants. The constants
  have no mutants. Existing skips remain: two timing changes in `run-child`, one equivalent target choice in `run-cli`,
  and the JVM exit in `-main`. `run`, `cache`, `guard` and `git` remain excluded by their namespace skips.
- An inverted restart loop initially timed out the self-check. Bound the fake child starts so it now fails promptly. The
  final mutation pass has no survivor or timeout. Deleted `.mutate-cache/` after the checks. Each mutation command used
  `nice`, but the sandbox denied the priority change and let Clojure run at its existing priority.
- Round 1 adds one `deftest` for each behavior: file writes during the plain handoff, a stuck mutant with a failed
  restore, and a cache that cannot be written. They fail against exported source from HEAD `8b1eff1`: 59 failed
  assertions out of 91, no errors. The guard test has 38 failures, the restore test has 8, and the cache test has 13.
- The guard test covers writes before the first child, during a child, after a child finishes, and before a later
  target. The cache test runs both modes with a blocked cache file. Direct child returns also cover repeated ids and the
  five-restart limit.
- Round 1 mutation checks killed all 75 mutants of the six changed definitions in `main`: `stuck-stop?` 3,
  `handoff-stop` 3, `resume-target` 12, `shared-baseline` 15, `mutate-source` 19, and `mutate` 23. Each final own-test
  pass used `--fresh`. None survived or timed out.
- Only `handoff-stop` needed the all-tests pass. Its two survivors remained with all tests. Added assertions for the
  stuck-thread message and the target report's exit code; the final own-test pass killed all 3 mutants. No new skips.
- Round 2 verification is in progress. Changes stay uncommitted in the worktree.
