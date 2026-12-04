---
id: MC-0075
title: "Compare with the last run only when it ran the same tests"
status: Done
labels: ["cache", "report", "bug"]
priority: high
created_date: "2026-12-04"
updated_date: "2026-12-04"
references:
  - https://github.com/olecve/mutacio-clj/pull/25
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

## Implementation

- Save the last report's test namespaces as sorted symbols and its `-a` setting beside its outcomes.
- Keep that test record with the last report when an interrupted run writes new outcomes. Read older caches without a
  test record, but do not compare them.
- Compare gaps only with a report that used the same namespaces and `-a`. Keep the cache key's namespace order for
  outcome reuse. Each target uses its own last report.
- Show the same explanation on the console and the page when tests differ. Record
  `:progress {:not-compared :other-tests}` in EDN. Add no gap tags or closed gaps in that case.
- Warn once when `-t` leaves out namespaces the default search finds. Keep the named tests unchanged. Child JVMs do not
  repeat that warning for the `-t` arguments their parent made.
- Add a regression that runs all fixture tests, then only the target's tests. The boundary mutant changes from killed to
  surviving without a new-gap tag. The test fails against the original source in five assertions.
- Cover old caches, reordered test names, changed `-a`, interrupted runs, separate target histories, and warnings.
- Update the reference and guide for test selection and progress comparisons.
