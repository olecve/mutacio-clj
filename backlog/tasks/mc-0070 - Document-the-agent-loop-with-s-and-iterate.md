---
id: MC-0070
title: "Document the agent loop with -s and --iterate"
status: Next
labels: ["docs"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The reference says that `-s REF` mutates "the lines the branch changed since it left this git ref". It does not say that
uncommitted changes count too. They do: `git/lines-since` runs `git diff <merge base> -- <file>`, which compares the
merge base with the working tree. A run before a commit is the usual case, so a reader should not have to try it.

Agents also did not find `--iterate`, which keeps the caught outcomes after a change and runs again only the gaps and
the new mutants, so one wrote a script to rerun only the definitions with open gaps (feedback from a consumer project,
2026-12-04).

### Fix

- The README and the guide lead with the loop that an agent or a person runs while they fix gaps: a first run with
  `-s main` (or `-s HEAD` before a commit), then `--iterate` after each change.

One sentence in the reference and the guide: `-s` counts the changes in the working tree, committed or not, and
`-s HEAD` mutates only the uncommitted lines. A test that runs `-s HEAD` on a file with only an uncommitted edit, if
none exists.

### Origin

Feedback from runs of v0.1.4 on a consumer project, 2026-12-04.

<!-- SECTION:DESCRIPTION:END -->
