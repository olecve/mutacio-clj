---
id: MC-0074
title: "Reuse the record of test calls across runs"
status: Done
labels: ["cache", "run"]
created_date: "2026-12-04"
updated_date: "2026-12-10"
references: ["https://github.com/olecve/mutacio-clj/pull/47"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

The baseline runs every test to record calls and test times. Repeated commands and new JVMs after stuck mutants pay that
cost even when the files did not change. Store the record and reuse it whole only with an exact key match.

The key includes the runner version, normalized classpath, ordered target namespaces, ordered test namespaces, result
options (`-a`, `--timeout`) and the whole hash of every file under the hashed source, test and resource paths. A changed
byte, `--fresh`, a missing record or an invalid record requires every baseline test. Keep one record per key, at most
eight, newest writes first. Reuse calls, times and the guard's write allowances only while all allowed files exist with
their stored hashes. Store a successful plain baseline fallback too, with selection off. Print reuse and the test count;
report the actual step time as `:baseline-ms` and mark reuse with `:baseline-reused?`.

Child JVMs use the same rules and receive every key input. The original baseline target order crosses a stuck-mutant
restart, so a shared parent record can be reused in its children. `--jvm-per-target` children reuse their own records.

<!-- SECTION:DESCRIPTION:END -->

## Decision history

The owner chose exact reuse after four review rounds found hidden paths in the partial design: dynamic loading through
`apply` or stored references, spec registrations, `defrecord` and `deftype` classes, namespaces outside code folders,
data reader dependencies and source files read as data. After an edit, the conservative fallbacks gave no saving on this
repository or the known user project. The previous measurement here ran every baseline test both times: 278.3 s, then
295.8 s after an HTML comment edit. That pair measured the rejected graph design, not exact reuse.

The graph code is saved on local branch `spike/mc-0097-namespace-graph` for MC-0097. That branch was left untouched.
[ADR 0018](../../docs/adr/0018-reuse-the-baseline-when-no-file-changed.md) remains Proposed and records this decision.

## Implementation

- `cache.clj`: whole-input baseline key, record validation, safe writes and pruning to eight records.
- `main.clj`: exact lookup, full baseline on a miss, whole coverage and write allowance reuse, console and EDN fields.
  Restarted JVMs load the original baseline targets in their original order; relative and absolute classpaths name the
  same key.
- `run.clj`: full baseline recording and staged plan checks stay. All target definitions can be recorded across scope
  selections, including namespaces with unbound vars.
- The reference, guide and CI timing table describe and show exact reuse.

## Removed and kept

Removed the namespace graph, its parser, partial baselines, per-namespace reruns and write snapshots, record merging,
fallback markers, partial failure and stuck-partial recovery, their tests and all eleven `test-projects/incremental-*`
projects. Removed the fixture `:invalid-arity` suppression and its mention in `CLAUDE.md`.

Kept exact reuse, changed-file, fresh, changed-option, changed-test-selection, corrupt-record, warning, write-allowance,
EDN round-trip, write failure and eight-record pruning tests. Existing shared baseline, staged plan, guard and real
stuck-mutant restart projects remain. The real restart tests now require one full baseline followed by reuse.

## Round 5 review fixes

All four findings were confirmed against the code and reproduced before the fixes.

1. **P1, target load order.** The key sorted targets, while a handoff child loaded its current target first. Keep the
   original target order in the key and load that order in every child. Baseline schema version 6 discards records from
   the sorted-key scheme. `baseline-key-keeps-target-load-order` failed before the fix: reversed targets reused a
   record. The real JVM test `handoff-loads-baseline-targets-in-the-original-order` failed before the fix: a load-time
   spec registration made the child's surviving numeric mutant count as killed. With the fix, the survivor remains and
   every child reuses the original baseline.
2. **P2, deleted generated file.** Restoring a hash did not restore the guard's file reference. Check every allowed
   file's current hash before reuse; missing, changed or unreadable files require the full baseline.
   `deleted-allowed-file-runs-a-full-baseline` failed before the fix with no baseline tests and a `:files-changed` stop
   for the added file. With the fix, the baseline recreates the file and both commands give the same mutant outcomes.
   `stored-write-allowances-require-every-file-and-its-bytes` also covers identical bytes, changed bytes, deletion, a
   directory in place of a file, multiple allowances and no allowances.
3. **P2, direct calls.** `mutate-source` forwarded only timeout, guard root and cache. Forward its options to
   `shared-baseline`. Both `direct-mutate-source-forwards-fresh-to-the-baseline` and
   `direct-mutate-source-forwards-all-tests-to-the-baseline-key` failed before the fix because the second real run
   reused the baseline. Both now run a full baseline.
4. **P2, plain fallback.** Two failed recordings followed by a successful plain run returned coverage that record
   validation rejected. Return the complete coverage shape with an empty recorded-definition set, so selection stays
   off. `plain-baseline-fallback-is-reused-with-times-and-write-allowances` failed before the fix: no record was saved,
   and the second command repeated both failed recordings. It now reuses the EDN record with no recording calls,
   retaining the note, test count, times and allowances. Every definition still runs every test, and `:no-coverage`
   stays zero.

The six main regression tests were run against the original code and failed for the behaviors above, then passed
together after the fixes (40 assertions before adding the allowance timing assertions). The guard helper test covers the
new hash check; its function did not exist before this fix. The existing cache round-trip test also checks that
allowance-check timing is not stored.

The new allowance check records whole milliseconds as `:baseline-write-check-ms` in each target's EDN report when a
matching record is found, whether it passes the check or requires a full baseline. This time is included in
`:baseline-ms` and shown in the CI timing table. Target loading remains in `:load-ms`; direct-call forwarding and
fallback record completion add no separate phase. No timing data from the new check is stored in the baseline cache.

ADR 0018, the reference and guide describe the ordered targets, allowance validation and plain fallback reuse. No
commit, push, branch switch, Codex review or local mutation check was run for round 5.

## Round 5 verification

- `clojure -M:test`: 607 tests, 2434 assertions, zero failures and errors. No timing test needed an isolated retry.
- The cache round-trip test passed separately with 3 assertions after adding the assertion that
  `:baseline-write-check-ms` is not cached.
- `clojure -M:cljfmt check src test test-projects`: passed. All Clojure formatting fixes used
  `clojure -M:cljfmt fix src test test-projects`.
- `clojure -M:clj-kondo --cache false --lint src test test-projects`: zero errors and warnings.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed with `PATH=~/.nvm/versions/node/v24.22.3/bin:$PATH`. npm
  used its cached package in offline mode.
- The CI timing script rendered a synthetic EDN report with `42 ms`, `3 ms` and `yes` in the Baseline, Write check and
  Reused columns. This only rendered the table; it ran no mutants.
- `git diff --check`: passed.

## Verification before round 5

- `clojure -M:test`: 600 tests, 2386 assertions, zero failures and errors. No timing test needed an isolated retry.
- `clojure -M:cljfmt check src test test-projects`: all source files formatted. Formatting fixes used cljfmt.
- `clojure -M:clj-kondo --lint src test test-projects`: zero errors and warnings. The same lint also passed with
  `--cache false`, after removing both the `:invalid-arity` suppression and the graph fixture's extra unresolved-var
  exclusion. `CLAUDE.md` no longer mentions the arity suppression.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: all Markdown formatted, with
  `PATH=~/.nvm/versions/node/v24.22.3/bin:$PATH`. npm used its installed package in offline mode.
- A sample EDN report rendered the CI timing table with `42 ms` and `yes` in its Baseline and Reused columns.

The requested timing command ran exactly twice, sequentially, with `-r` added only to capture the EDN timings outside
the project:

```bash
nice clojure -M:test:mutate mutacio.parser -d sym-name -r /tmp/mc0074-timing.edn
```

The first baseline took **271876 ms (271.876 s)** for **600 tests in 12 namespaces**. The reuse step took **324 ms
(0.324 s)**, with `:baseline-reused? true` and no baseline tests run. All hashed files were unchanged between commands.
Only `.mutate-cache/mutacio.parser.edn` was removed between them, keeping the baseline record so the second command
measured reuse rather than skipping all work through cached mutant outcomes. Both runs killed the same five mutant IDs,
with exit 0 and no survivors or timeouts. The sandbox rejected `nice`'s priority adjustment; both commands continued.
`.mutate-cache/` was deleted after the pair.

The work remains uncommitted on `feature/mc-0074-incremental-baseline`. No commit, push, branch switch, Codex review or
local mutation check was run. The two timing commands above were the only mutation commands.

## Changes by file

| File                                                                 | Change                                                                                                                                                                      |
| -------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `src/mutacio/cache.clj`                                              | Whole-input key and normalized classpath; keep validation, safe writes and eight-record pruning; remove graph analysis and partial-record fields.                           |
| `src/mutacio/main.clj`                                               | Exact lookup or full baseline; restore stored allowances and times; report reuse time and status; forward original baseline targets through restarted JVMs.                 |
| `src/mutacio/run.clj`                                                | Remove partial recording, namespace observers and merge support; retain full recording and staged checks; tolerate unbound vars while recording all target definitions.     |
| `test/mutacio/cache_test.clj`                                        | Keep exact key, record, corruption, write failure and pruning tests; replace separated source and test hashes with whole-key invalidation; remove graph and fallback tests. |
| `test/mutacio/main_test.clj`                                         | Real runs cover reuse, changed bytes, fresh runs, options, missing and corrupt records, allowances and child JVMs; remove partial-run scenarios and merge tests.            |
| `test/mutacio/run_test.clj`                                          | Keep the two recording safety tests for class values and unbound vars.                                                                                                      |
| `test-projects/handoff-redefs/test/mutacio/fixtures/target_test.clj` | Trigger the handoff file write after both stuck outcomes are stored, so the test still checks the guard when children reuse the baseline.                                   |
| `test-projects/incremental-*`                                        | Delete all eleven projects, 47 files. Existing exact-reuse and restart projects remain.                                                                                     |
| `.clj-kondo/config.edn`, `CLAUDE.md`                                 | Remove the arity suppression and its mention; restore the lint configuration from main.                                                                                     |
| `.github/scripts/mutation_summary.clj`                               | Add Baseline and Reused columns; show subsecond baseline work in milliseconds.                                                                                              |
| `docs/adr/0018-reuse-the-baseline-when-no-file-changed.md`           | Rename and rewrite the Proposed decision, with short history and rejected options.                                                                                          |
| `docs/adr/README.md`                                                 | Update the ADR title and link.                                                                                                                                              |
| `docs/reference.md`, `docs/mutation-testing.md`                      | Describe exact reuse, key inputs, child JVMs, guard allowances and report fields.                                                                                           |
| This task                                                            | Replace the rejected partial design and round-by-round notes with the current decision and verification.                                                                    |
