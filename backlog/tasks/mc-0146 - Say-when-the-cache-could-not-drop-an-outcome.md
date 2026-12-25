---
id: MC-0146
title: "Say when the cache could not drop an outcome"
status: Done
labels: ["cache", "bug"]
priority: high
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-25"
references: ["https://github.com/olecve/mutacio-clj/pull/81", "https://github.com/olecve/mutacio-clj/pull/85"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`forget!` in `src/mutacio/cache.clj` (about lines 535 to 539 and 552) treats a cache it cannot read as absent. With
`--fresh`, when the first mutant's file check fails and the old cache cannot be read at that moment, nothing is dropped
and `finish!` writes nothing, since no outcome completed. The next run can reuse the old outcome, while the stop message
(about line 477) says the next run runs the mutant again.

### Evidence

The astra review of PR 81 reproduced it. It was there before PR 81.

### Fix

Tell an unreadable cache from a missing entry. When the outcome could not be dropped, say so in the stop message instead
of promising a rerun.

### Acceptance checks

- [x] A test: the cache cannot be read when a mutant is forgotten, and the stop message does not promise a rerun.

### Origin

The astra review of PR 81, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
