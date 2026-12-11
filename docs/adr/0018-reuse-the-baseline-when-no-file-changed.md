# ADR 0018: Reuse The Baseline When No File Changed

## Status

Accepted, 2026-12-10

## Changes after acceptance

2026-12-11: [MC-0099](../../backlog/tasks/mc-0099%20-%20Close-three-edge-cases-of-the-reused-baseline.md) makes
`--fresh` reuse only baseline records made by the same command. Later JVMs reuse a record when its key matches,
including later targets after a handoff and the children of `--jvm-per-target`. Mutant outcomes stay fresh for each
target; a replacement JVM resumes its target's completed outcomes. A reused record must retain its created folders, and
a guarded run requires a record made with the guard.

## Context

The baseline runs every test once to record calls and test times. It can take several minutes. A new JVM after a stuck
mutant pays that cost again, as described in [ADR 0016](0016-keep-a-run-going-after-a-stuck-mutant.md). A repeated
command can also need to run mutants whose outcomes are missing, even though no file changed.

MC-0074 tried to rerun only the tests affected by an edit. Four review rounds found dependencies outside the static
namespace graph. The owner chose exact reuse. The graph implementation is saved on the local branch
`spike/mc-0097-namespace-graph` for MC-0097. The
[task notes](../../backlog/tasks/mc-0074%20-%20Reuse-the-record-of-test-calls-across-runs.md) record the decision and
checks.

## Decision

Reuse the whole baseline record only when its full key matches. Otherwise run every baseline test and store the new
record. `--fresh` always runs the full baseline.

The parts:

- **The key** holds the runner version, normalized classpath, ordered target namespaces, ordered test namespaces,
  options that change test results (`-a` and `--timeout`), and the hash of every file under the hashed source, test and
  resource paths, whole. It uses the outcome cache's paths and git ignore rules. No source or test file is separated
  from the key. The schema version separates these records from the rejected partial design.
- **The record** holds calls by definition, recording flags, fixture calls, hook flags, test counts, test times, the
  duration used for the default timeout and the file guard's write allowances. Record all definitions of each target so
  `-d` and `-s` selections can share it. Reuse the record whole and run no baseline tests. A successful plain baseline
  after two failed recordings is also stored. Its empty recorded-definition set turns off test selection. Keep its test
  count, times, note and write allowances.
- **Write allowances** can return only when every named file still exists with the stored hash. A missing file, changed
  bytes or an unreadable file requires the full baseline, even when the key matches.
- **Missing or invalid records** require a full baseline. An unreadable record or failed write prints a warning. A cache
  failure does not stop the mutation run.
- **Retention** keeps one `.baseline-<hash>.edn` per key, at most eight records, keeping the newest writes first.
- **Child JVMs** use the same key rules. A restart after a stuck mutant loads the original baseline targets in their
  original order, before the tests. It gets the tests, classpath and result options. `--fresh` applies only to the first
  JVM, as in ADR 0016. The children of `--jvm-per-target` reuse their records on repeated runs too.
- **The report** records the actual full baseline or reuse step in whole milliseconds under `:baseline-ms`. Stored test
  times do not count as work in the current run. `:baseline-reused?` says whether the record was reused. Both keys are
  absent when every mutant outcome is cached and no baseline is needed. The console names reuse and its test count. When
  a matching record is found, `:baseline-write-check-ms` records the allowance check in whole milliseconds, within
  `:baseline-ms`. This time goes in the EDN report and CI timing table, not the cache.
- **Direct calls** to `mutate-source` forward `:fresh` and all baseline key options, including `:all-tests` and
  `:timeout`.
- **Test assumptions** stay those of [ADR 0017](0017-check-a-definitions-tests-in-stages.md): isolated, deterministic
  tests. Stage checks still run without a mutation before a kill counts.

## Options

### Reuse the baseline when no file changed (chosen)

- Good, because matching whole inputs need no dependency analysis or baseline tests.
- Good, because a new JVM after a stuck mutant can reuse calls, times and write allowances.
- Bad, because every changed byte under the hashed paths requires the full baseline.
- Bad, because unchanged files do not capture external service state; the existing deterministic test assumption stays.

### Rerun only the test namespaces a change reaches, from a static require graph (rejected for now)

- Good, because unrelated test namespaces could be reused after an edit.
- Bad, because four review rounds found hidden paths: dynamic loading through `apply` or stored references, spec
  registrations, `defrecord` and `deftype` classes, namespaces outside the code folders, data reader dependencies and
  source files read as data.
- Bad, because after an edit the conservative fallbacks gave no saving on this repository or the known user project.
- MC-0097 revisits this option using the saved spike branch.

### Per test, from the call record (rejected: misses macros, literal and load-time values, multimethods)

- Good, because it could rerun fewer tests after a source edit.
- Bad, because calls do not capture macro expansion, literal values, values computed at load time or multimethod
  dispatch. A smaller record can miss tests and report false survivors.

### Keep the runner alive between runs (deferred)

- Good, because it can also save JVM startup and namespace loading (MC-0080).
- Bad, because it needs a managed process and rules for retained state.

## Consequences

- The unchanged timing pair on 2026-12-10 took 271.876 s for the full baseline and 0.324 s for reuse. The first ran 600
  tests in 12 namespaces; the second ran no baseline tests. Both killed the same five mutants, with no survivors or
  timeouts. Only mutant outcomes were removed between commands. The
  [task notes](../../backlog/tasks/mc-0074%20-%20Reuse-the-record-of-test-calls-across-runs.md) give the command and
  report times.
- Source, test and resource edits always require a full baseline. There is no partial baseline, graph parser, rerun per
  namespace, record merge or fallback marker.
- Unchanged runs can reuse the baseline even when mutant outcomes must run again. All cached outcomes still skip the
  baseline entirely.
- Write allowances return with the record only after their files pass the hash check. A mutant may repeat an allowed
  write only with the same bytes.
- The report and the CI timing table distinguish a reused baseline from a full one.

## Confirmation

- A repeated run with missing outcomes runs no baseline tests and gives the same mutant outcomes as the full run.
- Any changed byte in a source, test or resource file requires every baseline test.
- `--fresh`, changed result options, missing records and corrupt records require every baseline test.
- Test times and write allowances survive reuse unchanged.
- Missing or changed allowed files require a full baseline, which can restore identical generated files without a guard
  stop.
- A plain baseline fallback survives an EDN round trip and reuse, with test selection still off and its times and
  allowances intact.
- Restarted JVMs and repeated `--jvm-per-target` commands reuse records with all key inputs forwarded. Target load order
  stays the same, including load-time registrations.
- A changed target order changes the key. Direct `mutate-source` calls honor `:fresh` and changed result options.
- The cache keeps at most eight records and preserves the newest ones after a successful write.
- The two unchanged timing runs in the task notes show the full baseline and the reuse step.

## Implementation

1. MC-0074: exact record reuse, restart options, reports, tests and documentation.

## Revisit when

- MC-0097 demonstrates a dependency model that covers the hidden paths and saves time after edits in real projects.
- A user reproduces different outcomes with exact reuse and a fresh baseline under the same key.
- MC-0080 keeps the runner alive between commands and changes the retained state rules.

## More Information

- The task and measurement: [MC-0074](../../backlog/tasks/mc-0074%20-%20Reuse-the-record-of-test-calls-across-runs.md).
- The outcome cache: [ADR 0006](0006-mutation-test-cache-and-resume.md).
