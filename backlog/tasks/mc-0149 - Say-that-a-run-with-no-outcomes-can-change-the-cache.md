---
id: MC-0149
title: "Say that a run with no outcomes can change the cache"
status: Idea
labels: ["docs"]
priority: low
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/81"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`docs/reference.md` (about lines 806 to 808) says a run that reports no outcomes leaves the cache alone. A run that
drops a mutant's outcome through `forget!` changes it.

### Evidence

The astra review of PR 81 reproduced it. It was there before PR 81.

### Fix

Name this case in the reference.

### Acceptance checks

- [ ] The reference says when a run with no outcomes changes the cache.

### Origin

The astra review of PR 81, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
