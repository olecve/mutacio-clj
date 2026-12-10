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
  changed -- yes --> safe{All changes placed, no removed or renamed namespace, and no hidden dependencies?}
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
  namespaces with generated classes, including each `:gen-class :impl-ns`. Expand both list and vector prefix requires.
  Read declarations statically, without evaluating code. Only the configured source and test directories enter the graph
  (`--src-dir` and `--test-dir`, defaulting to `src` and `test`). Other classpath directories stay in the key, including
  Clojure resource templates with an `ns` form. Follow transitive dependencies, including dependencies between test
  namespaces. This is the namespace dependency rule used to refresh code.
- **Which tests run again:** all tests in a changed or new test namespace, and all tests in a namespace that directly or
  transitively requires a changed namespace. A changed namespace that no test namespace requires reruns no test. Removed
  tests lose their calls and times. Recording flags are refreshed from current definitions even when no test runs.
- **Full baseline fallbacks:** run every test with no stored record, a different key, `--fresh`, a removed or renamed
  namespace, or a changed file the graph cannot place. Additional fallback rules are conservative and require no code to
  load. A partial baseline must never select fewer test calls than a full baseline.
- **Hidden dependencies:** scan all Clojure files under the hashed paths, including function bodies. Calls outside `ns`
  forms to `require`, `use`, `load`, `load-file`, `load-string`, `requiring-resolve`, `resolve`, `ns-resolve`,
  `find-var` or `find-ns` require a full baseline after any change. Tagged literals outside `ns` forms have the same
  rule, without executing their readers. Both old and current markers count.
- **Reader and registration inputs:** keep `data_readers.clj`, `data_readers.cljc`, their reader implementation
  namespaces, `user.clj` and files with `defmethod`, `extend`, `extend-type`, `extend-protocol`, `alter-var-root`,
  `intern` or `set!` in the full-baseline key. A change to one requires every test. All registration targets count,
  including local ones, because resolving targets would need a more complex analysis. Startup files and registrations
  require the full baseline after any other code change too: an unchanged registration can read a changed routing var,
  and the require graph does not identify its consumers.
- **Recovery:** a failed partial baseline restores wrapped vars and runs every test. A stuck partial baseline discards
  the record and uses a fresh JVM per target.
- **The record** holds file hashes, the graph, calls by definition, fixture calls, recording flags, hooks, test counts
  and test times. Merge the new calls and times with those of reused tests. Store the file guard's write hashes by test
  namespace. Keep old allowances only for reused namespaces that still have a test or `test-ns-hook`, including
  hook-only namespaces. Drop them when the last test and hook are removed. A rerun namespace gets only the allowances
  its current baseline records.
- **The key** holds the runner sources, classpath, target namespaces, ordered test namespaces, `-a`, `--timeout` and the
  other outcome-key inputs, including `deps.edn`, resources and test projects. Use the existing git ignore rules. Keep
  one `.baseline-<hash>.edn` per key, at most eight records, pruning the oldest others after a successful write.
- **Test assumptions:** tests are isolated and deterministic, as in ADR 0017. Namespace dependencies cover macros,
  literal vars and computed load-time values through the graph. Registration forms use the conservative fallback above.
  Staged plan checks still run selected tests without a mutation before a kill counts.

## Options

### Per namespace, from the require graph (chosen)

- Good, because the same dependency rule covers compile-time work, runtime calls and load-time values.
- Good, because a small edit can reuse unrelated test namespaces without maintaining a form allowlist.
- Bad, because every test in an affected namespace runs, even if only one test reaches the change.
- Bad, because a test namespace that requires most project namespaces limits the saving.
- Bad, because hidden loading or resolution, reader tags, startup files and registrations require a full baseline after
  an edit.
- Bad, because code paths outside the configured source and test directories stay in the key, even if some are used as
  code.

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

- The replacement measurement on 2026-12-10 ran `nice clojure -M:test:mutate mutacio.parser -d sym-name` twice: 278.3 s
  for the first baseline and 295.8 s after an HTML comment edit. Both ran 658 tests in 12 namespaces, reused none and
  killed all five mutants, with no survivors or timeouts. The comment was restored byte for byte and `.mutate-cache/`
  was deleted. This pair preceded the final assertions for dependencies of unchanged registrations and custom CLI
  directories; both rules still select the same full baseline for this command. See the
  [task notes](../../backlog/tasks/mc-0074%20-%20Reuse-the-record-of-test-calls-across-runs.md).
- The earlier namespace-only measurement on 2026-12-10 took 269.8 s for the full baseline and 0.8 s after an HTML
  comment edit. Round 3 invalidates that saving: `mutacio.main` calls `requiring-resolve`, so a change anywhere under
  the hashed paths requires a full baseline when the runner tests itself. `html.clj` remains excluded from the runner
  hash, but hidden dependency detection still reaches it. The
  [task notes](../../backlog/tasks/mc-0074%20-%20Reuse-the-record-of-test-calls-across-runs.md) record the replacement
  measurement.
- Unchanged inputs can still reuse every baseline test when mutant outcomes are missing. Projects without the fallback
  markers can still reuse unrelated test namespaces after an edit.
- Reader and registration files can force more full baselines than necessary. This cost avoids a smaller call record and
  false survivors without loading code to discover dependencies.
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
- An unrelated namespace change reruns no test when no hidden-dependency marker exists. Data files, resource templates,
  hidden loads or resolution inside functions, tagged readers, startup registrations and removed or renamed namespaces
  require the full baseline. Vector prefix requires and generated-class implementation namespaces reach the same tests
  as a full baseline.
- A rerun test loses its old write allowances. A reused namespace keeps allowances for identical writes, including a
  hook-only namespace. Removing the last test and hook drops them.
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
