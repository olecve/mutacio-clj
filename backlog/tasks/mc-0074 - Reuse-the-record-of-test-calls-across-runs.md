---
id: MC-0074
title: "Reuse the record of test calls across runs"
status: Review
labels: ["cache", "run"]
created_date: "2026-12-04"
updated_date: "2026-12-09"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Each run that has a mutant to run runs the baseline: all the tests once, to record which tests call each function. On a
suite with integration tests this is slow, so agents name test namespaces with `-t` by hand to keep runs short (feedback
from a consumer project, 2026-12-04). The baseline is skipped only when every outcome comes from the cache, and
`--fresh` always runs it.

### Design

Keep an incremental baseline in the cache. After the first baseline, rerun only tests affected by a source or test file
change, and merge their calls and times with the unchanged tests' record. Tests are assumed isolated and deterministic.
The staged plan checks of ADR 0017 still run selected tests without a mutation before a kill counts, so a stale record
can cost time but cannot create a false kill.

- Keep one `.baseline-<hash>.edn` record per coverage key beside the outcome caches. Keep at most eight records,
  removing the oldest others after a successful write. Record the loaded project namespaces and their source or test
  files, file hashes, calls by definition, test times, fixture calls, recording status, hooks and test count. Cover all
  definitions in those namespaces, including helper sources outside the mutation targets and definitions outside `-d` or
  `-s`.
- Keep source and test hashes separate from a coverage key. The key holds the target namespaces, ordered test
  namespaces, runner source hash, classpath, `-a`, `--timeout`, and every other input file of the outcome key. This
  includes `deps.edn`, resources, docs and test projects. Use the existing git ignore rules. A file that cannot be
  placed in a loaded namespace stays in the key, since recorded calls cannot identify its readers.
- After a source edit, rerun tests recorded as calling that file only when its old and new versions contain plain
  function definitions and literal defs, with `ns`, `declare` and `comment`. Other forms, metadata and reader forms
  require the full baseline. This includes macros, multimethods, protocols, extensions, records, types, top-level
  `reify`, computed values and other load-time work. Wrappers cannot record those dependencies.
- Keep the file guard's write hashes in the record and restore them when tests are reused. Add or replace hashes from a
  partial baseline.
- After a source edit within the allowlist, rerun tests recorded as calling that file. After a test edit, run that
  file's current tests, including new ones. Drop removed tests' calls and times. Keep all other calls and times. Fixture
  calls into changed sources require every test again; a hook requires a full baseline after a covered file changes.
- Use a full baseline with no record, a changed key or namespace-to-file mapping, or `--fresh`. A failed partial run
  restores the wrapped vars before the full baseline. A stuck partial run discards the record and starts fresh JVMs for
  the full baseline and mutation work, one per target, as a live test thread cannot share their vars.
- Keep the existing skip when every mutant outcome is already cached. Then no baseline record is read or written.
- Ignore an unreadable or invalid record with a warning. A write failure warns and lets the run continue.
- Print the number of baseline tests run and reused. Keep `:baseline-ms` as this run's actual time, including failed
  attempts, and add `:baseline-tests-run` and `:baseline-tests-reused`. The EDN report holds no coverage record.

An edit to the runner itself still requires a full baseline because it changes the runner hash. ADR 0018 remains
Proposed; its round 1 update records the conservative rule, separate records and guard allowances.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- `cache.clj` shares file discovery with the outcome key, separates covered file hashes from the coverage key, validates
  and safely writes the EDN record, and discards a record after a stuck partial run.
- `run.clj` records an explicit test list, derives current recording flags, restores vars after a failed partial
  recording, and preserves staged checks.
- `main.clj` selects affected tests, merges their record, supplies the same coverage interface to every target, reports
  actual baseline work, and uses the existing child JVM machinery after a stuck partial recording.
- The reference describes the key, selection, fallbacks, console line and report keys. The guide explains reuse.

## Verification

- Isolated real runs cover unchanged records with missing outcomes, source edits, test edits, new and removed tests,
  `--fresh`, `-a`, a changed test namespace list, broken and invalid records, helper sources outside the targets, added
  and removed namespaces, fixture calls, existing and newly added hooks, replacing stale calls, and keeping reused test
  times. A partial failure or timeout falls back to every test; a stuck partial recording runs full baselines in fresh
  JVMs.
- Cache tests cover separate source and test hashes, resources, dependencies, unplaced sources, runner code, classpath,
  timeout, EDN round trips, write failures, discarding a record, and keeping the outcome cache of a namespace named
  baseline separate from the shared record.
- Against a temporary export of main `0fddf2ecb72191538f8b3f45e6fa50e14104b044`, eight new scenarios give 13 assertion
  failures and no errors. Main reruns every baseline test after a source or test edit and when only outcomes are
  missing; it has no baseline reuse counts or unreadable-record warning. The fresh and changed-key scenarios fail on the
  missing report counts. No branch was switched and no commit was made.
- The new hook regression failed with four assertions before the guard was added: the partial run bypassed the hook,
  reran only one test and saved the old `:hooked? false` flag. The guard checks the current hook flag as well as the
  stored one and requires a full baseline when they differ.
- A new uncalled definition is included in `:recorded` even when no test needs to rerun. Its regression failed with two
  assertions before the fix: the definition was absent, and its outcomes said survived instead of no coverage. The merge
  refreshes recording flags from current vars without executing tests.
- The measurement ran `nice clojure -M:test:mutate mutacio.parser -d sym-name` twice, sequentially. The baseline took
  269.3 s for 594 tests in the first run, and 8.4 s for 67 rerun tests and 527 reused tests in the second run. Both runs
  killed the same five mutants, with no survivors or timeouts. The temporary comment was in `src/mutacio/html.clj`,
  which the existing runner hash excludes; editing `parser.clj` would correctly require a full baseline. The comment was
  restored byte for byte and `.mutate-cache/` was deleted. The sandbox rejected `nice`'s priority adjustment, but both
  commands continued. This pair preceded the final hook and uncalled-definition regressions and fixes; no extra mutation
  run was made.
- Required checks pass:
  - `clojure -M:test`: 596 tests, 2327 assertions, zero failures and errors. No timing test needed an isolated retry.
  - `clojure -M:cljfmt check src test test-projects`: all files formatted.
  - `clojure -M:clj-kondo --lint src test test-projects`: zero errors and warnings.
  - `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: all Markdown formatted, with the requested Node path.
- Changes remain uncommitted on `feature/mc-0074-incremental-baseline`. No push, branch switch or Codex review was made.
  ADR 0018 remains Proposed; its round 1 update is described below.

## Round 1 fixes

- `cache.clj` classifies project sources with an allowlist, saves that classification and the guard's write hashes,
  names records by coverage key, and prunes to eight records. Unknown forms and read failures require every test. Both
  old and new classifications count, so removing an unrecordable form is safe.
- `main.clj` requires the full baseline after changes outside that allowlist and restores reused guard allowances before
  mutation work. Baseline timing includes classification, guard setup, record writes and pruning.
- Main regressions cover macro expansion, load-time function values, multimethod routing, removal of an unrecordable
  form, separate target JVMs and identical file writes. Cache tests cover classification, separate record paths,
  validation, write hashes and pruning. Focused main tests cover the nine CI survivors.

### Round 1 verification

- Against a temporary export of HEAD `e24f0cd1c8e0da283a8b4735a59cdebbc54e0efb`, all six new bug regressions fail: macro
  expansion, load-time values, multimethod routing, removal of an unrecordable form, separate target JVM records and
  identical file writes. Together they give 15 assertion failures and zero errors. The worktree stayed on its branch.
- Each named CI mutant was also applied alone in that export. Its focused test passes without the mutant and fails with
  it, with zero errors:

| CI survivor                                                                                                | Test in `mutacio.main-test`                                             |
| ---------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------- |
| `baseline-tests/91:47/seq->empty?`                                                                         | `baseline-with-an-unchanged-hook-reuses-every-test`                     |
| `merge-baselines/102:38/0->1`, `merge-baselines/102:51/0->1`                                               | `merging-baselines-keeps-a-zero-duration`                               |
| `reusable-baseline/121:33/and->or`, `reusable-baseline/121:38/=->not=`, `reusable-baseline/122:38/=->not=` | `reused-hook-requires-the-same-files-and-tests`                         |
| `shared-baseline/167:24/when->when-not`                                                                    | `a-stuck-partial-baseline-discards-its-record-before-starting-children` |
| `mutate/517:83/true->false`                                                                                | `a-stuck-partial-baseline-requests-fresh-child-baselines`               |
| `mutate-in-children/793:103/0->1`                                                                          | `child-baseline-retry-time-starts-at-zero-when-a-child-has-no-baseline` |

- The requested six-definition main mutation check against `mutacio.main-test` was repeated with `--fresh` after
  strengthening the load-time capture fixture. It killed all 109 mutants, with zero survivors, coverage gaps, unviable
  mutants or timeouts. Two default-timeout retries ended with test failures; no timeout counted as a kill.
- The seven changed cache definitions were checked against `mutacio.cache-test`. The first run killed 66 of 69 mutants.
  A test for a baseline with no recorded calls closed `baseline-entry?`'s `every? -> some` survivor. The `--iterate` run
  killed all 67 selected mutants, and a final run with `--fresh` and without `--iterate` also killed all 67, with zero
  survivors, coverage gaps, unviable mutants or timeouts.
- Two cache mutants have explicit skip reasons. Changing schema version 2 to 3 still separates the schema from earlier
  records; the number has no other meaning. Changing the timestamp comparator from `>` to `>=` only chooses a different
  record when write times tie; either tied record may be removed.
- All mutation commands ran one at a time under `nice`. The sandbox rejected the priority adjustment, and the commands
  continued.

- Final checks pass against the final code and fixtures:
  - `clojure -M:test`: 623 tests, 2522 assertions, zero failures and errors. No timing test needed an isolated retry.
  - `clojure -M:cljfmt check src test test-projects`: all files formatted. Formatting fixes used cljfmt.
  - `clojure -M:clj-kondo --lint src test test-projects`: zero errors and warnings.
  - `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: all Markdown formatted, with the requested Node path.
- `.mutate-cache/` was deleted after the mutation checks. All changes remain uncommitted on
  `feature/mc-0074-incremental-baseline`. No push, branch switch or Codex review was made.
