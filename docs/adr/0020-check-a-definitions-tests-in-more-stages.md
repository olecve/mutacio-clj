# ADR 0020: Check A Definition's Tests In More Stages

## Status

Proposed, 2026-12-22

## Context

[ADR 0017](0017-check-a-definitions-tests-in-stages.md) checks the tests of a definition in two stages. The first stage
holds the first tests of the ordered list, up to 1 s of baseline time. When a mutant passes it, the runner checks all
the selected tests on the normal code (the full check), and only then runs the rest of them on the mutant.

The list is ordered by namespace group, cheapest group first by the sum of its test times, and by time within each group
(`ordered-tests` in `run.clj`). The first unit always runs, even when it alone takes more than 1 s: a slow test, or a
group that its once-fixtures keep whole. On 2026-12-20 the first check of `absolute-classpath` ran one test for 3.5 s.

The full check is a major cost of `mutacio.main` in the nightly run. On 2026-12-20 (run `50607169893`, commit
`18002ee`), counted from each target's `:plan-stages` and each mutant's `:killed-by`:

- The first checks of all 13 targets took 149.6 s, and the full checks took 2244.5 s.
- `mutacio.main` had 17 full checks over 16 definitions, 2240.5 s of its 5276 s. A report joins the checks of all JVMs
  of a target, so `mutate` has two.
- The only other full check was `owner-token` in `mutacio.lock`, 3.9 s.
- In `mutacio.main`, 151 mutants were killed by a test after the first stage, and none survived. The median killing test
  sat at 13% of its list.

The run of 2026-12-19 (run `50469509334`, same commit) looks the same: 12 full checks in `mutacio.main` took 1556.4 s.

Both runs stopped `mutacio.main` early with `:files-changed`, the bug that MC-0117 fixed. Each reported 398 mutants and
left 110 mutants in 15 definitions unreached. A complete run reaches more definitions, so it can spend more time in
checks.

For each definition of `mutacio.main` with a full check on 2026-12-20, the deepest test that killed one of its mutants:

| Definition             | Selected tests | First stage | Deepest killing test | Full checks |
| ---------------------- | -------------- | ----------- | -------------------- | ----------- |
| `absolute-classpath`   | 81             | 1           | 31                   | 473.1 s     |
| `jvm-options`          | 71             | 3           | 22                   | 394.5 s     |
| `counted`              | 205            | 2           | 10                   | 200.3 s     |
| `write-target-report`  | 183            | 8           | 18                   | 170.4 s     |
| `combined-report-path` | 122            | 9           | 24                   | 153.3 s     |
| `with-jvm`             | 170            | 10          | 65                   | 141.4 s     |
| `handoff-stop`         | 49             | 32          | 34                   | 131.3 s     |
| `run-child`            | 20             | 8           | 10                   | 107.6 s     |
| `mutate-in-child`      | 34             | 24          | 27                   | 99.4 s      |
| `with-baseline-trace`  | 163            | 2           | 10                   | 80.7 s      |
| `shared-baseline*`     | 159            | 2           | 94                   | 75.9 s      |
| `reusable-baseline`    | 82             | 2           | 6                    | 51.8 s      |
| `mutate`               | 97             | 3           | 91                   | 47.4 s      |
| `mutate-source`        | 139            | 4           | 107                  | 47.2 s      |
| `prepare-source`       | 146            | 4           | 46                   | 45.3 s      |
| `baseline-guard`       | 80             | 2           | 56                   | 20.8 s      |

For the five costliest definitions, every mutant dies in the first 40% of the list. Yet the full check still runs every
selected test on the normal code, end-to-end tests included. The slowest of them took 32.7 s in the baseline.

A position in the list is not a time, though, and the report does not keep the baseline time of each test. The time a
mutant took to reach its killer is a better guide. For each definition, and each JVM that checked it, the estimate takes
the `:ms` of its slowest killed mutant. That time includes the run of the first stage and the replay after the full
check, so it is an upper bound. It is 140.2 s for `absolute-classpath`, 93.1 s for `jvm-options`, 31.2 s for `counted`,
and under 36 s for all the others.

From these times, an estimate of the checks after the first stage in `mutacio.main`, if each check takes about its
budget:

| Stages, in seconds of baseline time | 2026-12-20 | 2026-12-19 |
| ----------------------------------- | ---------- | ---------- |
| 1 and the rest (today)              | 2240.5 s   | 1556.4 s   |
| 1, 10, 60 and the rest              | 1469.1 s   | 1360.4 s   |
| 1, 10, 100, 300 and the rest        | 1097.5 s   | 1092.7 s   |
| 1, 3, 10, 30, 100, 300 and the rest | 1151.9 s   | 960.2 s    |
| 1, 10, 60, 150 and the rest         | 901.5 s    | 899.5 s    |
| 1, 10, 60, 180 and the rest         | 961.5 s    | 959.5 s    |

With stages up to 60 s, `absolute-classpath` and `jvm-options`, the two costliest definitions, still need the full
check. A 150 s stage holds both of them and costs the least in this estimate. But `absolute-classpath` reached its
killer at 140.2 s, and its full check took 16% longer on 2026-12-20 than on 2026-12-19. A 180 s stage leaves room for
that. The estimate is rough: a mutant run is not a baseline run, and a check does not end exactly at its budget. Only a
nightly can measure the gain.

This record replaces only the split into two stages of ADR 0017. These parts of ADR 0017 stay:

- Each `deftest` is isolated.
- After a check, the mutant runs the checked tests again.
- Each definition checks its own stages.
- A failed check falls back to every test.
- A check that loops stops the run with `:plan-stuck`.

How should the runner split a definition's tests, so that the slow tests run on the normal code only when a mutant gets
that far?

## Decision

Chosen option: "More stages by baseline time", because most mutants of the costly definitions die early in the list. A
stage is then checked only when a mutant reaches it, and the estimate above cuts the checks after the first stage in
`mutacio.main` by 57% and 38% in the two nightlies.

```mermaid
flowchart TD
  start([Mutant of a definition]) --> s[Next stage]
  s --> checked{Stage checked on the normal code?}
  checked -- yes --> run[Run the mutant against the tests of the stage]
  checked -- no --> restore{Normal code restored?}
  restore -- no --> restoreerror([Stop with the restore error, as today])
  restore -- yes --> check[Check the tests from the start to the end of this stage]
  check --> result{Check result?}
  result -- passed --> replay[Load the mutant again and run the checked tests]
  result -- failed --> every[This and the rest of the definition's mutants in this JVM run every test]
  result -- loops --> stuck([Stop with :plan-stuck])
  run --> k{Killed?}
  replay --> k
  every --> k
  k -- yes --> killed([Killed])
  k -- no --> last{Last stage, or every test ran?}
  last -- no --> s
  last -- yes --> surv([Survivor])
```

A replacement JVM after a stuck mutant checks the plan again.

- **Stages.** The list keeps its order. The stages end at 1 s, 10 s, 60 s and 180 s of baseline time, counted from the
  start of the list. The last stage holds the rest. A unit is a test, or a namespace group that its once-fixtures keep
  whole. A stage ends before the unit that would take it past its budget. Each stage holds at least one unit. So a unit
  that passes more than one budget skips the stages in between, and a short plan has fewer stages. A plan with missing
  test times keeps one stage, as today.
- **Checks.** The check of a stage runs every test from the start of the list to the end of that stage, in order. It is
  the full check of ADR 0017 on a shorter list.
- **State between stages.** The first mutant that needs a new stage runs all the checked tests again after the check, as
  ADR 0017 does after the full check. Later mutants run the checked stages one after another, each test once.
- **Retry.** A mutant run that times out runs once more, as today. The retry runs all the checked tests, from the start
  of the list to the end of the last checked stage. Its limit is three times the limit of that check. This is what the
  runner does today after the full check, with the full list. A retry never runs a test that no check passed. When the
  retry passes, the mutant goes on with the next stage. A fixed `--timeout` or a stuck run gets no retry, as today.
  After a failed check falls back to every test, a retry runs every test, as today. Its limit is three times the
  all-tests mutant limit calculated from the measured baseline.
- **Timeouts.** A mutant run uses the limit of its stage's check. The run of the own test namespace, after a kill by
  another namespace, keeps the rule of ADR 0017. It runs all the own tests of the full list. So until the last stage is
  checked, its limit is the larger of the mutant run's limit and the all-tests mutant limit. The runner calculates the
  all-tests mutant limit from the measured baseline. After that, it is the larger of the mutant run's limit and the
  limit of the last check. All limits include fixture time.
- **Time of a mutant.** A mutant's `:ms` is the sum of all its runs: each stage, each replay and each retry.
- **Report.** `:plan-ms` stays the total check time of a definition. `:plan-stages` keeps one entry per check, in order,
  with `:tests`, `:ms`, `:kind` and a new `:stage`, counted from 1. The entries of all JVMs of a target are joined, as
  today. In the trace, each `:plan-check` step in `:steps` gets `:stage`. `:small-steps` still sums the steps of each
  JVM, kind and definition, without the stage.

## Options

### More stages by baseline time (chosen)

Stages at 1 s, 10 s, 60 s, 180 s and the rest. Each check runs all the tests up to the end of its stage.

- Good, because a definition whose mutants all die early never checks its slow end-to-end tests.
- Good, because each check is the full check of ADR 0017 on a shorter list, so a kill means the same as today.
- Bad, because a definition with a survivor checks the earlier stages again, and its first mutant at each new stage
  replays the checked tests. The repeated checks are usually near 10 + 60 + 180 s, but a large unit can pass them.
- Bad, because the budgets are fixed, and they come from the times of one suite. A suite with other test times can need
  other budgets.

### Check only the new tests of each stage (rejected)

The same stages, but each check runs only the tests that the stage adds.

- Good, because a definition with a survivor spends no more time in checks than today.
- Bad, because a killing test is then checked without the tests that run before it in the mutant run. Isolated tests
  make that safe, but a test that is not isolated can give a false kill. The full check of today runs the tests in the
  same order as the mutant run.

### Keep two stages (rejected)

The first stage and the full check of ADR 0017, unchanged.

- Good, because there are no middle checks, and the first mutant past the first stage replays its tests only once.
- Good, because the code and the report stay as they are.
- Bad, because on 2026-12-20 `mutacio.main` spent 2240.5 s in full checks, while the estimate for more stages is 961.5
  s.

### Start with the test that killed the same mutant in an earlier run (deferred)

Deferred to step 2 of MC-0112. It needs the killers of the last run, and the nightly starts with no cache, so it would
read them from the last nightly's report. A missing, renamed or failing earlier killer must change only the order, never
an outcome. Together with stages, a killer moved to the front also means fewer stages to check.

### Run the checks in parallel worker JVMs (deferred)

Deferred because it does not remove the work: the slow tests still run on the normal code. The parallel mutant workers
of [ADR 0011](0011-run-mutants-in-parallel-worker-jvms.md) are not built yet.

## Consequences

- A definition checks only the stages its mutants reach. A mutant that dies in a middle stage starts no later check.
- A definition with a survivor and a plan of more than two stages checks every stage. Its checks and replays then take
  longer than today. A plan with missing times, or a short plan with two stages, costs the same as today. After a failed
  check, the mutants run every test, and later stages are not checked. The report shows each check and each mutant's
  full `:ms`.
- A full list that fails alone, or loops, is found only when a mutant reaches the last stage. ADR 0017 already has this
  limit after the first stage.
- A mutant run of a middle stage gets the shorter limit of that stage's check. A mutant that only makes a test slower
  can then time out where today's full limit would let it pass. For example, a check of 10 s gives a limit of 17 s, and
  51 s on the retry. The outcome can change from survived to timed out. A timeout stays `:timeout` in the report and is
  excluded from the score. It is accepted for the exit code when no gaps remain. ADR 0017 already has this for the first
  stage.
- `mutacio.socket-worker` does not get faster. On 2026-12-20 it had no full check, and its mutants took 3524 s of its
  4222 s.

## Confirmation

- Tests on the test projects give the same outcomes with two stages and with more: a mutant that only a slow test kills,
  a test that passes only after another test, a fallback to every test, and a plan that loops.
- A test shows that a mutant killed in a middle stage starts no later check.
- A test shows that a survivor checks every stage, that `:plan-stages` lists each check with its `:stage`, and that the
  mutant's `:ms` holds every run.
- Tests show that a timeout after several checked stages retries all the checked tests, and no other test. A test shows
  that an own test namespace with a slow fixture past the second stage keeps the baseline's limit until the last stage
  is checked.
- `-a` runs every test in the usual order, without stages, as today.
- A test shows that a mutant that only slows a test past a middle stage's limit times out, and the outcome is named in
  the report as a timeout.
- A complete nightly before the merge, with the fix of MC-0117, is the measurement before. The first complete nightly
  after the merge has less time in `mutacio.main`, compared over the definitions that both runs reached. The time
  compared is the plan checks (`:plan-ms`) and the mutants (`:ms`) together, since more stages add replays.
- Its outcomes are compared with the nightly before, mutant by mutant ID, and each difference is explained. A mutant
  that moves between killed and timed out is checked by hand. The nightlies of 2026-12-19 and 2026-12-20, on the same
  commit, already differ on two such mutants in `mutate`.

## Implementation

1. MC-0112, step 1: the stages, the tests, the report and the docs.
2. MC-0112, step 2, in a later pull request: start with the killers of the last run.

## Revisit when

- A nightly after the merge still spends more than a quarter of the time of `mutacio.main` in plan checks.
- A nightly has a survivor in more than one in ten of the definitions that check a later stage.
- A nightly after the merge shows a definition that checks every stage although its killers are in an early one, or that
  the estimate above was wrong by more than half.
- The parallel mutant workers of ADR 0011 change how plans run.

## More Information

- The task: [MC-0112](../../backlog/tasks/mc-0112%20-%20Run-the-tests-most-likely-to-catch-a-mutant-first.md).
- The two stages: [ADR 0017](0017-check-a-definitions-tests-in-stages.md) and
  [MC-0088](../../backlog/tasks/mc-0088%20-%20Check-the-tests-of-a-definition-in-stages.md).
- The traces that found the cost:
  [MC-0111](../../backlog/tasks/mc-0111%20-%20Trace-where-a-run-spends-its-time-across-all-its-JVMs.md) and
  [MC-0115](../../backlog/tasks/mc-0115%20-%20Find-why-stuck-mutants-in-main-cost-an-hour.md).
- The stage code: `ordered-tests`, `test-stages`, `test-plan`, `checked-test-plan`, `next-test-plan`, `run-stage` and
  `run-mutant` in [`src/mutacio/run.clj`](../../src/mutacio/run.clj).
- The nightly runs of 2026-12-19 (`50469509334`) and 2026-12-20 (`50607169893`) of the
  [Nightly mutation check](../../.github/workflows/nightly.yml).
