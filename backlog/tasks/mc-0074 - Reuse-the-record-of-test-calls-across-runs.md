---
id: MC-0074
title: "Reuse the record of test calls across runs"
status: Review
labels: ["cache", "run"]
created_date: "2026-12-04"
updated_date: "2026-12-10"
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

Store one baseline record per coverage key, with at most eight records. Select complete test namespaces from the static
namespace dependency graph of all Clojure files under the hashed source and test paths. Read `:require`, `:use`,
`:require-macros` and imports of generated project classes. A changed or new test namespace runs again, as does one that
transitively requires a changed namespace. Reuse every other test's calls and times. Refresh recording flags for new
definitions without running tests.

Use the full baseline with no record, a different key, `--fresh`, unplaced changed files such as data or files without
an `ns` form, removed or renamed namespaces, or hidden code loading or resolution outside `ns` forms, including function
bodies. Reader tags also require the full baseline after any change. Changes to reader implementations, startup files or
registration forms require every test. Only configured source and test directories enter the graph; other classpath
roots remain in the full-baseline key. A failed partial baseline restores wrapped vars and retries every test; a stuck
partial baseline discards the record and uses fresh target JVMs.

Keep the key inputs, record merge, outcome-cache skip and warning behavior. Store guard write allowances by test
namespace and retain old allowances only for reused tests. Report actual baseline time, tests run again and reused, and
test namespaces run again. ADR 0018 remains Proposed.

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

## Namespace dependency redesign

This design replaces the round 1 form allowlist and the round 2 per-test fixes. Namespace dependencies cover macro
expansion, protocols, multimethods, literal vars and load-time computations, including dependencies between test
namespaces.

- `cache.clj` reads the graph statically from all namespace files, including unloaded namespaces, and saves file
  mappings, hashes and dynamic-load markers in schema 3. Data and unplaced files remain in the key. Existing separate
  records, pruning and safe writes remain.
- `main.clj` follows transitive namespace dependencies, selects all tests in affected test namespaces and merges calls
  and times. New definitions refresh their recording flags without running tests. Old write allowances survive only for
  reused namespaces.
- `run.clj` observes complete baseline namespaces, including fixtures and hooks, so guard allowances can be attributed
  to their namespace.
- New real-run cases compare literal vars, computed load-time values and macros in test namespaces against full
  baselines. Existing macro, captured-value and multimethod cases remain. Real runs also cover data-file and
  top-level-require fallbacks, unrelated namespaces, and dropping rerun tests' write allowances.
- Removed tests: `plain-functions-and-literal-defs-have-recordable-dependencies`,
  `compile-time-dispatch-and-load-time-work-require-every-test`,
  `baseline-inputs-identify-unrecordable-source-files-but-not-test-files`,
  `baseline-inputs-exclude-each-selected-test-namespace-from-source-classification`, and
  `incremental-baseline-reruns-after-removing-an-unrecordable-form`. They asserted the removed classification.
  `reused-hook-requires-the-same-files-and-tests` is also removed: affected namespaces now execute their hooks directly.
  Fixture, hook and added-namespace expectations now follow the namespace graph.

### Namespace redesign verification

- All 40 incremental scenarios pass together: 109 assertions, zero failures and errors. Partial runs now execute
  selected namespaces directly, including a changed namespace with a hook and no test vars. Tests for partial failures,
  timeouts and stuck threads identify the selected namespace instead of an explicit test list.
- Guard regressions cover reused writes during a partial run, dropping a rerun test's old allowances, and dropping
  allowances when a namespace loses its last test. Allowances are retained only for current tests that are actually
  reused.
- Static parser tests cover prefix requires, `:use`, `:require-macros`, Clojure reader conditionals, unloaded
  namespaces, grouped imports, default and named generated classes, multiple generated classes, unreadable and
  multiple-namespace files, and source-path boundaries. Reading a declaration executes neither custom data readers nor
  reader evaluation.
- The initial main check found three behavioral survivors: the two changed-file predicates with unchanged top-level
  loads, and helper recording outside the mutation targets. New real-run assertions kill them. An unused Boolean
  argument to the guard snapshot produced an equivalent mutant; the snapshot now passes `nil` because it uses only the
  returned hashes.
- The final main check selected `baseline-tests`, `merge-baselines`, `reusable-baseline` and `shared-baseline` against
  `mutacio.main-test`. It checked all 69 mutants: 68 killed, one timed out, zero survivors, coverage gaps or unviable
  mutants. After the stuck timeout, the run completed the remaining mutants in a fresh JVM. The timed-out mutant,
  `shared-baseline/152:16/when->when-not`, was checked separately in memory against
  `incremental-baseline-reuses-every-test-when-only-outcomes-are-missing`: the original passed all six assertions, and
  the mutant failed three assertions with zero errors in 280 ms. No source file was changed for this proof. The other
  default-timeout retry ended with a test failure.
- The final cache check selected `lib-names`, `load-time-children`, `namespace-dependencies`, `baseline-inputs`,
  `baseline-entry?` and `write-baseline!` against `mutacio.cache-test`. It killed all 82 mutants, with zero survivors,
  coverage gaps, unviable mutants or timeouts. The earlier five survivors led to grouped-import and reader-evaluation
  tests, a test-project key regression, rejecting multiple `ns` forms, and collecting every generated class. The
  schema-version mutation keeps its existing skip reason: any new version separates old records.
- Mutation checks ran one at a time under `nice`. Final `--iterate` checks reran every selected mutant because the
  runner sources changed. The environment rejected the priority adjustment, but the commands continued.
- The requested repository measurement ran `nice clojure -M:test:mutate mutacio.parser -d sym-name` exactly twice, after
  removing the check cache. The first baseline took 269.8 s for 642 tests in 12 test namespaces. After a comment edit in
  `src/mutacio/html.clj`, the second took 0.8 s for 54 rerun tests in one test namespace, with 588 tests reused. Both
  runs killed the same five mutants with no survivors or timeouts. The comment was restored byte for byte.
- This measurement is favorable for the require graph: only `mutacio.html-test` depends on HTML through `ns` forms. The
  full baseline spent 175.0 s in `mutacio.main-test`, which requires most other project namespaces. An edit that reaches
  it reruns all 223 tests there, so this pair does not establish the saving for that case.
- Final required checks are recorded below. Earlier verification sections describe the previous design only.

Final checks against the namespace design:

- `clojure -M:test`: 642 tests, 2553 assertions, zero failures and errors. No timing test needed an isolated retry.
- `clojure -M:cljfmt check src test test-projects`: all files formatted. Source formatting fixes used cljfmt.
- `clojure -M:clj-kondo --lint src test test-projects`: zero errors and warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: all Markdown formatted, with the requested Node path. The
  installed formatter was also run with npm offline mode to avoid registry metadata delays.
- `.mutate-cache/` was deleted after checks and measurement. `html.clj` matches its saved original bytes. Changes remain
  uncommitted on `feature/mc-0074-incremental-baseline`; no push, branch switch or Codex review was made. ADR 0018
  remains Proposed.

## Round 3 review fixes

All seven findings are valid. Each regression is isolated and compares real incremental runs with full baselines where
practical.

1. Hidden dependencies inside functions: scan every Clojure file under the hashed paths, including named and anonymous
   function bodies, for `require`, `use`, `load`, `load-file`, `load-string`, `requiring-resolve`, `resolve`,
   `ns-resolve`, `find-var` and `find-ns` outside `ns`. Any such call requires the full baseline after any change. The
   scan also covers Clojure files outside code directories. Both old and current markers count.
2. Vector prefix requires: distinguish ordinary libspec vectors by a missing or keyword second item. Expand prefix
   vectors just like prefix lists. A real routing regression and parser cases cover vector children, bare children and
   ordinary libspecs.
3. Reader dependencies: read `data_readers.clj` and `data_readers.cljc` as EDN and keep their implementation namespaces
   in the full-baseline key. Tagged literals outside `ns` also force the full baseline after any change. This broader
   fallback covers readers installed outside those maps and never executes a reader during analysis. The real regression
   changes a reader expansion from `g` to `f`.
4. Startup registrations: keep `user.clj` and files containing `defmethod`, `extend`, `extend-type`, `extend-protocol`,
   `alter-var-root`, `intern` or `set!` in the full-baseline key. This includes local registrations and function bodies;
   no target resolution is needed. Startup files and registrations also force the full baseline after any other code
   change, since an unchanged registration can read changed routing data and its consumers have no reverse require edge.
   A separate startup namespace installs a method used by tests that never require it. The regression covers both
   editing the registration and editing its routing dependency.
5. Generated classes: add every `:gen-class :impl-ns` dependency. The real regression defines a generated class in an
   isolated classloader and changes its implementation from `g` to `f`.
6. Resource templates: code directories come only from `--src-dir` and `--test-dir`, defaulting to `src` and `test`.
   Other classpath directories remain fully keyed, even for readable Clojure namespace forms. Unknown code directories
   conservatively use the same full-baseline rule. The real regression reads a classpath template with `slurp` and
   `io/resource`; after an edit both incremental and fresh runs reject the failing baseline.
7. Hook-only namespaces: retain allowances for a reused namespace that still has tests or `test-ns-hook`. Rerun
   namespaces get only their current writes. Removing the last test and hook drops old allowances. Separate regressions
   cover retaining an unchanged hook's identical writes and removing its allowances.

Schema 4 separates these rules from the previous records. The existing `:baseline-ms` includes static analysis and cache
work. No new unmeasured run phase was added. ADR 0018 remains Proposed.

### Round 3 verification

- All seven real-run regressions fail against temporary copies of the pre-fix `d48a948518b86a31fefe97ae5f8f1c7ba4bcb96d`
  sources: 21 assertion failures and zero errors. The worktree stayed on its branch and no source was reverted for this
  check.
- Parser and key tests cover all ten hidden calls in named and anonymous functions, vector prefixes, multiple generated
  implementations, reader tags without reader execution, both reader map filenames, registration removal, startup files,
  explicit code directories and resource classpath roots.
- `mutacio.main` contains `requiring-resolve`; other runner and test files also have hidden dependency markers. The
  previous 0.8 s saving after an HTML comment edit is therefore invalid with the safe rules. The replacement measurement
  and final checks follow below.

- A final conservative extension covers dependencies of unchanged registrations. Before that extension, the added
  routing-var scenario failed two assertions with no errors and reproduced false survivors. Registration and `user.clj`
  markers now require a full baseline after any code change. Unit assertions cover every registration marker and
  `user.clj`.
- CLI runs now pass `--src-dir` and `--test-dir` to baseline analysis. Classpath roots alone never establish code
  consumption; unrecognized custom code roots, including those in child runs without explicit directory options, remain
  in the full-baseline key.
- The requested measurement ran exactly twice, sequentially, after removing the cache. The first baseline took **278.3
  s** for **658 tests in 12 namespaces**. After a comment edit in `src/mutacio/html.clj`, the second took **295.8 s**,
  again for **658 tests in 12 namespaces**, with **zero reused tests**. Both runs killed the same five mutants, with no
  survivors or timeouts. The sandbox rejected `nice`'s priority adjustment but both commands continued. The comment was
  restored byte for byte and `.mutate-cache/` was deleted. This pair preceded the final assertions and fallback for
  dependencies of unchanged registrations and forwarding custom CLI directories. Those changes preserve the
  full-baseline selection of this default-directory command; no extra timing or mutation command was run.

- Passing custom directories from the CLI exposed an absolute-path warning in an existing real-run test. Baseline
  analysis now resolves absolute paths directly and relative paths against the project root. A unit assertion verifies
  that equivalent absolute and relative code directories give the same key. The affected real-run test and the
  directory, registration and CLI assertions pass together: four tests, 25 assertions, zero failures and errors.

Final checks against the round 3 fixes:

- `clojure -M:test`: 658 tests, 2635 assertions, zero failures and errors. No timing test needed an isolated retry in
  the final run.
- `clojure -M:cljfmt check src test test-projects`: all source files formatted. All Clojure formatting fixes used
  cljfmt.
- `clojure -M:clj-kondo --lint src test test-projects`: zero errors and warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: all Markdown formatted, with the requested Node path. The
  installed formatter used npm offline mode to avoid registry metadata delays.
- `html.clj` matches its saved original bytes and `.mutate-cache/` is absent. Changes remain uncommitted on
  `feature/mc-0074-incremental-baseline`. No commit, push, branch switch, Codex review or local mutation check was run.
  Only the two requested timing mutation commands ran.
