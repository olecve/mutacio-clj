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

Store the baseline's record in the cache. On the next run, run again only the tests that the change can affect, and
reuse the record of the rest.

```mermaid
flowchart TD
  start([A run that needs a baseline]) --> stored{A stored record with the same key, and no --fresh?}
  stored -- no --> full[Full baseline: every test, then store the record]
  stored -- yes --> diff[Hash each source and test file and compare with the record]
  diff --> pick[Tests to run again: those that called into a changed source file, and those in changed or new test files]
  pick --> part[Partial baseline: only those tests]
  part --> ok{It passes?}
  ok -- no --> full
  ok -- yes --> merge[Merge the new record of those tests with the stored record of the rest]
  full --> mutants([Mutants, with the staged plan checks])
  merge --> mutants
```

The parts:

- **The record** holds, for each test, the definitions it called, the source file of each, and its time, with the hash
  of each source and test file.
- **The key** holds what else changes what a test calls: the runner's own sources, `deps.edn` and the classpath, the
  test namespaces of the run, and the options that change coverage. A different key runs the full baseline.
- **Which tests run again:** each test whose record shows a call into a changed source file, and each test in a changed
  or new test file. A removed test leaves the record.
- **Safe by design:** a test that reached no changed file runs the same code as before, since tests are isolated and
  deterministic (ADR 0017). A wrong record can only cost time: the staged plan checks still check the selected tests of
  a definition without a mutation before any kill counts.
- **`--fresh` runs the full baseline,** so the nightly run measures everything.

## Options

### Run again only the tests a change can affect (chosen)

- Good, because a rerun after a small edit runs a few tests, not all of them.
- Good, because a wrong record can cost time but cannot make a false kill.
- Bad, because the cache holds one more file, and the runner needs to know which file each definition is in.
- Bad, because it relies on deterministic tests: a test whose calls depend on time or chance can keep an old record.

### Reuse the record only when no file changed (rejected)

Rejected because after an edit the record is never reused, and an edit is the usual reason to run again.

### Keep the runner alive between runs (deferred)

- Good, because it also saves the start of the JVM and the loading of the namespaces (MC-0080).
- Bad, because it needs a process to manage and its own rules for state. The stored record is the first step, and
  MC-0080 can build on it.

## Consequences

- A rerun after a small edit spends seconds, not minutes, on its baseline. Measured on the runner's own code
  (`mutacio.parser -d sym-name`): the full baseline took 269 s and ran 594 tests; after a comment edit in one source
  file, the baseline took 8.4 s, ran 67 tests and reused 527. Both runs killed the same five mutants.
- The runner's own sources are part of the key. When the runner checks its own code and an edit touches what the runner
  runs, the full baseline runs. A project's own edits do not change the runner, so they get the partial baseline.
- A new `test-ns-hook` runs the full baseline, and a definition added since the last run reports no coverage as after a
  full baseline, without running a test.
- The console says how many tests ran again and how many were reused. The report keeps `:baseline-ms` for the time
  spent.
- `--fresh`, the nightly run and a change to the runner or its dependencies run the full baseline.

## Confirmation

- A second run with no change runs no baseline test, with the same outcomes.
- An edit to one source file runs again only the tests that call into it, with the same outcomes as a full baseline.
- A changed test file, a new test, `--fresh`, a different key and a broken record behave as described.

## Implementation

1. MC-0074: the stored record, the partial baseline, the merge, the tests and the docs.

## Revisit when

- Partial baselines often fail and fall back to the full one.
- Users report outcomes that differ between a reused and a full baseline.
- The runner is kept alive between runs (MC-0080).

## More Information

- The task: [MC-0074](../../backlog/tasks/mc-0074%20-%20Reuse-the-record-of-test-calls-across-runs.md).
- The cache: [ADR 0006](0006-mutation-test-cache-and-resume.md).
