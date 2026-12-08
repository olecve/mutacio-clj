# ADR 0017: Check A Definition's Tests In Stages

## Status

Proposed, 2026-12-08

## Context

Before the first mutant of a definition, the runner runs every test that the definition selects once without a mutation:
the plan check. It shows that the tests pass alone, without the tests that ran before them in the baseline, and it gives
the time for the timeout. A kill counts only when its tests passed without the mutation.

The coverage record maps each function that a test reaches to that test. An end-to-end test reaches most of the runner,
so it selects most definitions. The nightly run of 2026-12-07 shows the cost:

```mermaid
pie showData
  title Time of the nightly run of 2026-12-07 (seconds)
  "Plan checks" : 2946
  "Baseline" : 240
  "Mutants" : 225
  "Other" : 10
```

- `mutacio.forms`: 28 plan checks of about 53 s each, 1263 s in all, for 195 mutants that took 3 s.
- The 28 checks ran 3426 tests, of which 158 were distinct.
- The fast tests come first (MC-0079), so most mutants die before a slow test runs. Every kill outside `mutacio.main`
  came from a fast namespace.

Today, for each definition:

```mermaid
flowchart LR
  def[Definition] --> check[Check every selected test without a mutant, about 53 s]
  check --> m1[Mutant 1: a fast test fails, killed]
  check --> m2[Mutant 2: a fast test fails, killed]
  check --> mn[Mutant N: ...]
```

## Decision

Check the selected tests of a definition in stages. The full plan is checked only when a mutant passes the fast tests.

```mermaid
flowchart TD
  def([Definition]) --> split[Split the selected tests: a fast first stage and the rest, by baseline times]
  split --> c1[Check the first stage once, without a mutant]
  c1 --> next{A mutant is left?}
  next -- no --> done([Definition done])
  next -- yes --> run1[Run the mutant against the first stage]
  run1 --> k1{Killed?}
  k1 -- yes --> next
  k1 -- no --> full{Full plan checked?}
  full -- no --> c2[Check the full plan once, without a mutant]
  c2 --> run2
  full -- yes --> run2[Run the mutant against the rest of the tests]
  run2 --> k2{Killed?}
  k2 -- yes --> next
  k2 -- no --> surv[Survivor]
  surv --> next
```

The parts:

- **The first stage.** The selected tests in their order, fastest first, while their baseline times stay within
  `max(1000 ms, 10% of the plan's baseline time)`, and at least one test. A namespace group stays whole when its
  once-fixtures need it. A plan with missing test times keeps one stage.
- **The rules of a check stay.** Each stage check has the fallback to every test when it fails and the `:plan-stuck`
  stop when it loops.
- **A kill is valid** only from tests that passed without the mutation in the same stage, as today.
- **Same outcomes.** A mutant has the same outcome as with the check of the full plan first. The first mutant that needs
  the rest of the tests runs the first stage again after the full check, since that check can change test state.
- **Identical lists run once.** A stage with the same ordered test list as one already checked in the target reuses that
  check.
- **The report** keeps `:plan-ms` as the total check time of each definition, and shows the time of each stage.

## Options

### Stages: a fast first stage, the full plan only when needed (chosen)

- Good, because the slow check runs only for definitions where a mutant passes the fast tests.
- Good, because every kill still comes from tests that passed without the mutation.
- Bad, because a definition with a survivor pays both checks, which is a little more than today.
- Bad, because the runner has two checks and two test lists per definition.

### Check each distinct test list once (part of the decision, not enough alone)

- Good, because it is simple and safe.
- Bad, because the lists overlap but are rarely the same: it saves about 615 s of 2946 s.

### Check only before a survivor is reported (rejected)

Rejected because a kill also needs its tests to pass without the mutation. A test that fails alone would count as a
kill.

### Take the plan from the baseline, with no plan check (rejected)

Rejected because the baseline runs every test together. It does not show that a subset passes alone, or that it ends.

### Parallel worker JVMs first (deferred)

Deferred because even with no mutant time at all, the run would save about 4 minutes. The checks are the cost.

## Consequences

- A run is much faster. `mutacio.parser` with all tests and `--fresh`, before and after: the plan checks took 455 s and
  0.2 s, and the target 456 s and 1.1 s. The 25 mutants had the same outcomes and the same killing tests. The baseline,
  about 3 minutes, is now the main cost of a run.
- When every mutant of a definition dies in the first stage, the full plan is never checked. A full plan that fails
  alone, or loops, is then not found: the run does not fall back to every test, and does not stop at `:plan-stuck`.
  Every kill still comes from tests that passed without the mutation, so no outcome is wrong.
- A definition with a survivor runs two checks.
- The time of a check now depends on the stage; the timeout of a mutant follows the stage that runs.

## Confirmation

- Tests that run the same project with the full check first and with stages get the same outcomes: a test that passes
  only after another test, a mutant that only a slow test kills, a fallback to every test, and a plan that loops.
- A nightly run after the merge shows less time in plan checks.

## Implementation

1. MC-0088: the stages, the memo by test list, the tests, the report and the docs.

## Revisit when

- Nightly runs still spend most of their time in plan checks.
- Survivors are common, so most definitions pay both checks.
- Parallel worker JVMs (milestone `m-0`) change how plans run.

## More Information

- The task: [MC-0088](../../backlog/tasks/mc-0088%20-%20Check-the-tests-of-a-definition-in-stages.md).
- The measurement: [MC-0083](../../backlog/tasks/mc-0083%20-%20Spike-reuse-stored-times-in-later-runs.md) and the
  nightly run of 2026-12-07.
- The fast tests first:
  [MC-0079](../../backlog/tasks/mc-0079%20-%20Run-the-fast-tests-of-a-mutant-first-and-show-what-the-slow-ones-cost.md).
