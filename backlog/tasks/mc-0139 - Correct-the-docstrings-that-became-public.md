---
id: MC-0139
title: "Correct the docstrings that became public"
status: Done
labels: ["docs"]
priority: low
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/78", "https://github.com/olecve/mutacio-clj/pull/79"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

PR 78 made about 70 private functions public. Some kept docstrings that were already wrong or do not follow the
docstring rules of `CLAUDE.md`:

- `run-child` in `src/mutacio/main.clj` (about line 1267) says it returns an exit code, but it always returns a map.
- Docstrings in `src/mutacio/main.clj` (about lines 1102 and 1104) and `src/mutacio/run.clj` (about lines 408, 740 and
  942 to 960) leave code, keywords and `--fresh` outside backticks.

### Evidence

The astra review of PR 78 found them.

### Fix

Correct the return value of `run-child`, put code in backticks, and check the other docstrings that PR 78 made public
against the code.

### Acceptance checks

- [x] Each docstring of a function that PR 78 made public matches what the function does and follows `CLAUDE.md`.

### Origin

The astra review of PR 78, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
