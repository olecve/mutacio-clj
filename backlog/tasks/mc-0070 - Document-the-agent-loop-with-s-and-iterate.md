---
id: MC-0070
title: "Document the agent loop with -s and --iterate"
status: Done
labels: ["docs"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references:
  - https://github.com/olecve/mutacio-clj/pull/30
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

## Implementation

- Lead the README and guide with `-s main` (or `-s HEAD`) followed by `--iterate` after each change.
- Explain in the guide and reference that uncommitted changes count and `-s HEAD` selects only those lines.
- No `-s HEAD` test existed. Add `run-cli-since-head-mutates-only-uncommitted-lines` in `main_test.clj` with a temporary
  git repository and no `with-redefs`. Its four mutants all belong to the edited line and definition.

## Verification

- `clojure -M:test`: 447 tests, 1,580 assertions, 0 failures, 0 errors.
- `clojure -M:cljfmt check src test test-projects`: 0 formatting errors.
- `clojure -M:clj-kondo --lint src test test-projects`: 0 errors, 0 warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`, with Node v24.22.3 on `PATH`: 0 formatting errors.
- No mutation check was needed because `src/` did not change.
