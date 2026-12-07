---
id: MC-0084
title: "Go on in a new JVM after a stuck mutant"
status: Review
labels: ["run", "bug"]
priority: high
created_date: "2026-12-07"
updated_date: "2026-12-07"
references: []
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
- [ADR 0016](../../docs/adr/0016-go-on-in-a-new-jvm-after-a-stuck-mutant.md) records the decision. It replaces the stop
  rule of ADR 0010, which is now partially superseded by ADR 0015 and ADR 0016.
- A stuck plan starts no new JVM: its tests loop with no mutation, so they would loop in the new JVM too, and the cache
  has no outcome for it.
- Update the guide and reference. Accepted ADR 0010 states the old stop behavior as a decision; leave it unchanged.

## Verification

- `clojure -M:test`: 503 tests, 1,889 assertions, no failures or errors.
- Five real-JVM regression scenarios cover both modes, the five-restart limit, file changes and a final loop before a
  later target. They fail on an exported copy of main's source: 37 failed assertions out of 52, no errors. The four
  requested scenarios account for 29 failed assertions. Main's file-change behavior already stops correctly; that
  scenario fails because its report lacks the new empty `:restarts` vector.
- `clojure -M:cljfmt check src test test-projects`: passed. `clojure -M:clj-kondo --lint src test test-projects`: zero
  errors and warnings. `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed with the requested Node PATH.
- Mutation checks against `mutacio.main-test` killed all 96 mutants of the nine changed definitions: 59 in the first
  fresh pass and 37 in the final fresh pass. The all-tests check ran only `mutate-in-child`, the definition with a
  survivor. It confirmed the redundant write; after removal, its own tests killed all 9 mutants. The constants have no
  mutants. Existing skips remain: two timing changes in `run-child`, one equivalent target choice in `run-cli`, and the
  JVM exit in `-main`. `run`, `cache`, `guard` and `git` remain excluded by their namespace skips.
- An inverted restart loop initially timed out the self-check. Bound the fake child starts so it now fails promptly. The
  final mutation pass has no survivor or timeout. Deleted `.mutate-cache/` after the checks. Each mutation command used
  `nice`, but the sandbox denied the priority change and let Clojure run at its existing priority.
- No open work remains for this task. Changes stay uncommitted in the worktree.
