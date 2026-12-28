---
id: MC-0159
title: "Shorten the guide and the reference"
status: Review
labels: ["docs"]
dependencies: []
created_date: "2026-12-28"
updated_date: "2026-12-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`docs/mutation-testing.md` has about 8,000 words and `docs/reference.md` about 13,600. Each pull request added a
paragraph for its edge case, so the docs now explain how the runner works inside, such as core reservations and handoffs
between JVMs, next to what a user must know. Users and agents have to read a lot to find one answer.

### Fix

- The guide shows the tasks a user does: run it, read the report, run again, skip a mutant, run it each night. About
  3,000 words.
- The reference lists every option, outcome, exit code, report key and file, in tables where it helps, with one line for
  each edge case a user can meet. About 6,000 words.
- Details of how the runner works inside go to docstrings or are dropped.
- `CLAUDE.md` says the docs describe what a user sees or must do.

### Acceptance checks

- [ ] Every fact a user or an agent needs to run mutacio and read its output is still in the docs.
- [ ] The guide is at most about 3,500 words and the reference at most about 7,000.
- [ ] Every link and anchor works.

<!-- SECTION:DESCRIPTION:END -->
