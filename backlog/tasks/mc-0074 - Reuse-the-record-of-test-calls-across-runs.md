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

The baseline runs every test to record calls and test times. Repeated commands and new JVMs after stuck mutants pay that
cost even when the files did not change. Store the record and reuse it whole only with an exact key match.

The key includes the runner version, normalized classpath, target namespaces, ordered test namespaces, result options
(`-a`, `--timeout`) and the whole hash of every file under the hashed source, test and resource paths. A changed byte,
`--fresh`, a missing record or an invalid record requires every baseline test. Keep one record per key, at most eight,
newest writes first. Reuse calls, times and the guard's write allowances. Print reuse and the test count; report the
actual step time as `:baseline-ms` and mark reuse with `:baseline-reused?`.

Child JVMs use the same rules and receive every key input. The original baseline target set crosses a stuck-mutant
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
  Restarted JVMs retain the original baseline targets; relative and absolute classpaths name the same key.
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

## Verification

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
