---
id: MC-0074
title: "Reuse the record of test calls across runs"
status: Review
labels: ["cache", "run"]
created_date: "2026-12-04"
updated_date: "2026-12-08"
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

- Keep `.baseline.edn` beside the outcome caches. Record the loaded project namespaces and their source or test files,
  file hashes, calls by definition, test times, fixture calls, recording status, hooks and test count. Cover all
  definitions in those namespaces, including helper sources outside the mutation targets and definitions outside `-d` or
  `-s`.
- Keep source and test hashes separate from a coverage key. The key holds the target namespaces, ordered test
  namespaces, runner source hash, classpath, `-a`, `--timeout`, and every other input file of the outcome key. This
  includes `deps.edn`, resources, docs and test projects. Use the existing git ignore rules. A file that cannot be
  placed in a loaded namespace stays in the key, since recorded calls cannot identify its readers.
- After a source edit, rerun tests recorded as calling that file. After a test edit, run that file's current tests,
  including new ones. Drop removed tests' calls and times. Keep all other calls and times. Fixture calls into changed
  sources require every test again; a hook requires a full baseline after a covered file changes.
- Use a full baseline with no record, a changed key or namespace-to-file mapping, or `--fresh`. A failed partial run
  restores the wrapped vars before the full baseline. A stuck partial run discards the record and starts fresh JVMs for
  the full baseline and mutation work, one per target, as a live test thread cannot share their vars.
- Keep the existing skip when every mutant outcome is already cached. Then no baseline record is read or written.
- Ignore an unreadable or invalid record with a warning. A write failure warns and lets the run continue.
- Print the number of baseline tests run and reused. Keep `:baseline-ms` as this run's actual time, including failed
  attempts, and add `:baseline-tests-run` and `:baseline-tests-reused`. The EDN report holds no coverage record.

An edit to the runner itself still requires a full baseline because it changes the runner hash. ADR 0018 belongs to the
owner and is not part of this implementation.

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
- Changes remain uncommitted on `feature/mc-0074-incremental-baseline`. No push, branch switch, Codex review or ADR was
  made.
