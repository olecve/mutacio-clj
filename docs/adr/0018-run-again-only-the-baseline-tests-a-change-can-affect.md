# ADR 0018: Run Again Only The Baseline Tests That A Change Can Affect

## Status

Proposed, 2026-12-08

## Context

Each run that has a mutant to run starts with the baseline: every test runs once, so the runner records which tests call
each definition and how long each test takes. For the runner's own code the baseline takes about 4.5 minutes, and after
the staged plan checks of [ADR 0017](0017-check-a-definitions-tests-in-stages.md) it is the largest part of a run:

```mermaid
pie showData
  title A nightly run after ADR 0017, the first four targets (seconds)
  "Baseline" : 275
  "Targets apply, error, forms, html" : 50
```

A person or an agent reruns after each small edit, with `-s` or `--iterate`, and pays the whole baseline each time. Most
tests never reach the edited file.

## Decision

Store the baseline record in the cache. After an edit, run again every test in each test namespace that depends on a
changed namespace. Reuse the calls and times of the other test namespaces.

```mermaid
flowchart TD
  start([A run that needs a baseline]) --> stored{A stored record with the same key, and no --fresh?}
  stored -- no --> full[Full baseline: every test, then store the record]
  stored -- yes --> graph[Read namespace dependencies and compare file hashes]
  graph --> changed{Any file changed?}
  changed -- no --> merge
  changed -- yes --> safe{All changes placed, no removed or renamed namespace, and no code loads outside ns forms?}
  safe -- no --> full
  safe -- yes --> pick[Select changed or new test namespaces and those that transitively require changed namespaces]
  pick --> part[Run every test in the selected namespaces]
  part --> ok{The partial baseline passes?}
  ok -- no --> recovery[Restore wrapped vars; if stuck, discard the record and use fresh target JVMs]
  recovery --> full
  ok -- yes --> merge[Merge new calls and times with reused tests; drop old write allowances of rerun namespaces]
  full --> mutants([Mutants, with the staged plan checks])
  merge --> mutants
```

The parts:

- **The graph** comes from the `ns` forms of every Clojure file under the hashed source and test paths, including
  namespaces that are not loaded or mutation targets. Read `:require`, `:use`, `:require-macros` and imports of project
  namespaces with generated classes. Read declarations statically, without evaluating code. Follow transitive
  dependencies, including dependencies between test namespaces. This is the namespace dependency rule used to refresh
  code.
- **Which tests run again:** all tests in a changed or new test namespace, and all tests in a namespace that directly or
  transitively requires a changed namespace. A changed namespace that no test namespace requires reruns no test. Removed
  tests lose their calls and times. Recording flags are refreshed from current definitions even when no test runs.
- **Full baseline fallbacks:** no stored record, a different key, `--fresh`, a changed file without a place in the
  graph, a removed or renamed namespace, or code loaded outside an `ns` form through a top-level `require`, `use`,
  `load`, `load-file` or `load-string`. Unknown files include data, resources and Clojure files without a readable `ns`
  form. A load outside the graph requires a full baseline after any file change, since the graph cannot identify its
  readers. A failed partial baseline restores wrapped vars and runs every test. A stuck partial baseline discards the
  record and uses a fresh JVM per target.
- **The record** holds file hashes, the graph, calls by definition, fixture calls, recording flags, hooks, test counts
  and test times. Merge the new calls and times with those of reused tests. Store the file guard's write hashes by test
  namespace. Keep old allowances only for namespaces whose tests are reused. A rerun namespace gets only the allowances
  its current baseline records.
- **The key** holds the runner sources, classpath, target namespaces, ordered test namespaces, `-a`, `--timeout` and the
  other outcome-key inputs, including `deps.edn`, resources and test projects. Use the existing git ignore rules. Keep
  one `.baseline-<hash>.edn` per key, at most eight records, pruning the oldest others after a successful write.
- **Test assumptions:** tests are isolated and deterministic, as in ADR 0017. Namespace dependencies cover macros,
  literal vars, computed load-time values, protocols and multimethods without classifying their forms. Staged plan
  checks still run selected tests without a mutation before a kill counts.

## Options

### Per namespace, from the require graph (chosen)

- Good, because the same dependency rule covers compile-time work, runtime calls and load-time values.
- Good, because a small edit can reuse unrelated test namespaces without maintaining a form allowlist.
- Bad, because every test in an affected namespace runs, even if only one test reaches the change.
- Bad, because a test namespace that requires most project namespaces limits the saving.
- Bad, because dynamic code loads outside `ns` forms require a full baseline after an edit.

### Per test, from the call record (rejected: misses macros, literal and load-time values, multimethods)

- Good, because it can run fewer tests after a source edit.
- Bad, because recorded function calls miss macro expansion, literal vars, values computed when an unchanged file loads,
  and multimethod routing. Macros in test namespaces have the same problem.
- Bad, because two review rounds exposed more missing dependencies after each patch. A form allowlist cannot establish
  the namespace dependency rule.

### Reuse the record only when no file changed (rejected)

Rejected because an edit is the usual reason to run again, and this option pays for the full baseline after every edit.

### Keep the runner alive between runs (deferred)

- Good, because it also saves the start of the JVM and the loading of the namespaces (MC-0080).
- Bad, because it needs a process to manage and its own rules for state. The stored record is the first step, and
  MC-0080 can build on it.

## Consequences

- Measured on 2026-12-10 with two consecutive `nice clojure -M:test:mutate mutacio.parser -d sym-name` runs in this
  worktree: the full baseline took 269.8 s for 642 tests in 12 test namespaces. After a comment edit in
  `src/mutacio/html.clj`, the baseline took 0.8 s, ran 54 tests in one test namespace and reused 588 tests. Both runs
  killed the same five mutants, with no survivors or timeouts. The comment was restored byte for byte.
- This HTML edit is a favorable case: its require graph reaches only `mutacio.html-test`. `mutacio.main-test` requires
  most other project namespaces. A change that reaches it reruns all 223 tests there; that namespace took 175.0 s in the
  full baseline. The measurement does not show the saving for that case.
- Editing runner sources changes the coverage key and requires the full baseline when the runner tests itself.
  `html.clj` is excluded from that runner hash, so its comment edit measures namespace selection.
- A new uncalled definition still reports no coverage. A test namespace's fixtures and `test-ns-hook` run when its tests
  run again, even when a namespace has a hook but no test vars.
- The console names tests run again, tests reused and test namespaces run again. The report records actual elapsed time
  in `:baseline-ms`, including graph construction, guard snapshots, failed attempts and cache writes. Reused test time
  does not count. It also records `:baseline-tests-run`, `:baseline-tests-reused` and `:baseline-test-namespaces-run`.
- The baseline is still skipped when all mutant outcomes are cached. Unreadable records and failed writes keep their
  warning and fallback behavior.

## Confirmation

- Unchanged inputs reuse every test, even when outcomes must run again.
- Changed dependencies rerun complete test namespaces, with the same outcomes as a fresh baseline.
- Literal vars read through another namespace, load-time computations in unchanged files, macros in source and test
  namespaces, and multimethod changes give the same outcomes as a full baseline.
- An unrelated namespace change reruns no test. Data files, unplaced files, dynamic top-level loads and removed or
  renamed namespaces require the full baseline.
- A rerun test loses its old write allowances. A reused test keeps allowances for identical writes.
- Partial failures and stuck threads recover as described. Separate target JVMs keep their own records, and pruning
  bounds the number at eight.

## Implementation

1. MC-0074: the stored record, the partial baseline, the merge, the tests and the docs.

## Revisit when

- Partial baselines often fail and fall back to the full one.
- Users report outcomes that differ between a reused and a full baseline.
- Measurements show that one widely dependent test namespace dominates the partial baseline. Then consider splitting
  that test namespace or measuring a more detailed dependency model.
- The runner is kept alive between runs (MC-0080).

## More Information

- The task: [MC-0074](../../backlog/tasks/mc-0074%20-%20Reuse-the-record-of-test-calls-across-runs.md).
- The cache: [ADR 0006](0006-mutation-test-cache-and-resume.md).
