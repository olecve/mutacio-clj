---
id: MC-0075
title: "Compare with the last run only when it ran the same tests"
status: Next
labels: ["cache", "report", "bug"]
priority: high
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

"Since the last run" (`cache/with-progress`) compares the outcomes of this run with those of the last run, which
`cache/open!` reads from the cache file as `:previous` whatever tests that run used. A run with fewer test namespaces,
such as `-t new-ns-test`, cannot kill the mutants that only the left-out tests kill, and the console marks them as new
gaps, as if the code had lost coverage. On 2026-12-04, an agent on a consumer project ran a narrow `-t` after a full run
and read such "new survivors"; with the other test namespace back, all were killed.

### Fix

- Record with the last run the test namespaces it ran and whether `-a` was given.
- Compare with the last run only when this run ran the same tests. Otherwise say "Not compared with the last run: it ran
  other tests." and tag no gap as new or still open.
- When `-t` leaves out test namespaces that the default search under `--test-dir` finds, say so once, since a gap may be
  one that a left-out test closes.
- Test: a run with every test namespace, then one with a single `-t`; no gap is marked new, and the console says why.

<!-- SECTION:DESCRIPTION:END -->
