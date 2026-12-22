# ADR 0017: Check A Definition's Tests In Stages

## Status

Accepted, 2026-12-08 (proposed 2026-12-08); partially superseded by ADR 0020

## Outcome

2026-12-08: the first stage now has a fixed budget of 1 s of baseline time (MC-0094), not
`max(1000 ms, 10% of the plan's baseline time)`. Once MC-0093 let the first stage split a namespace without once
fixtures, the 10% share let a long plan pull slow end-to-end tests into the first stage. In the nightly run of
2026-12-08, `mutacio.forms` first stages held about 100 tests and took about 8 s each, and the target took 182 s,
against 6 s in the run before MC-0093. The sections below keep the decision as it was proposed.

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
The runner assumes that each `deftest` is isolated: it sets up the state it needs and does not rely on state that
another `deftest` changed, such as an atom, a system property or a file. Selected tests run in an order of their own, so
a test that passes only after another test can fail without the mutant, and the mutant counts as killed. A test runner
that runs tests in a random order finds such tests. Until a suite is isolated, `-a` runs every test for each mutant in
the usual order, without stages.

```mermaid
flowchart TD
  def([Definition]) --> split[Split the selected tests: a fast first stage and the rest, by baseline times]
  split --> c1[Check the first stage once, without a mutant]
  c1 --> next{A mutant is left?}
  next -- no --> done([Definition done])
  next -- yes --> mode{Using every test after a fallback?}
  mode -- yes --> every[Run the mutant against every test]
  every --> next
  mode -- no --> run1[Run the mutant against the first stage]
  run1 --> k1{Killed?}
  k1 -- yes --> next
  k1 -- no --> full{Full plan checked?}
  full -- no --> c2[Check the full plan once, without a mutant]
  c2 --> replay[Replay the mutant against the full selected plan]
  replay --> k2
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
- **State between stages.** The first mutant that needs the rest of the tests runs the first stage again after the full
  check, since that check can change test state. A retry after expansion runs the whole selected plan, including the
  first stage that prepares state for the rest. The own-test run gets the full checked plan's timeout, or the mutant
  run's limit if larger. Before the full check, it uses the baseline's timeout. Both include fixture time.
- **Each definition checks its own stages.** A mutant can change shared test state between definitions, even when they
  select the same ordered tests.
- **The report** keeps `:plan-ms` as the total check time of each definition, and shows the time of each stage in
  `:plan-stages`.

## Options

### Stages: a fast first stage, the full plan only when needed (chosen)

- Good, because the slow check runs only for definitions where a mutant passes the fast tests.
- Bad, because a definition with a survivor pays both checks, which is a little more than today.
- Bad, because the runner has two checks and two test lists per definition.
- Bad, because tests that share setup or cleanup across namespaces need `-a`.

### Confirm each kill by running the killing test again (rejected: the rerun itself can change shared state and hide a later mutant)

Rejected because an isolated rerun can cache the original value and hide the next mutant, even with `-a`.

### Check each distinct test list once (rejected: a mutant can change test state between definitions)

- Good, because repeated lists would save about 615 s of the 2946 s of checks.
- Bad, because a mutant can leave shared test state dirty before the next definition. Reusing the earlier check misses
  the failure that a fresh check would find, so it can count a false kill.

### Check only before a survivor is reported (rejected)

Rejected because a kill also needs its tests to pass without the mutation. A test that fails alone would count as a
kill.

### Take the plan from the baseline, with no plan check (rejected)

Rejected because the baseline runs every test together. It does not show that a subset passes alone, or that it ends.

### Parallel worker JVMs first (deferred)

Deferred because even with no mutant time at all, the run would save about 4 minutes. The checks are the cost.

## Consequences

- In the round 2 measurement of
  [MC-0088](../../backlog/tasks/mc-0088%20-%20Check-the-tests-of-a-definition-in-stages.md), `mutacio.parser` with all
  test namespaces and `--fresh` took 2.697 s in the target phase, against 456.066 s on main. Plan checks took 1.636 s.
  The same 25 mutant IDs were killed. The baseline took 253.414 s.
- When every mutant of a definition dies in the first stage, the full plan is never checked. A full plan that fails
  alone, or loops, is then not found: the run does not fall back to every test, and does not stop at `:plan-stuck`.
- Each `deftest` must be isolated: a test that relies on state another `deftest` changed can give a false kill. A
  random-order test run finds such tests; `-a` runs every test in the usual order until a suite is fixed. The runner's
  own suite and a consumer project's suite passed shuffled runs (2026-12-08).
- Checks are repeated for each definition, even when their ordered test lists are equal.
- A definition with a survivor runs two checks.
- The time of a check now depends on the stage; the timeout of a mutant follows the stage that runs.

## Confirmation

- Tests that run the same project with the full check first and with stages get the same outcomes: a test that passes
  only after another test, a mutant that only a slow test kills, a fallback to every test, and a plan that loops.
- Regression tests reproduce dirty state across definitions, cleanup in a later namespace, a consumed token before a
  transient timeout, an own test that takes 2.5 s, and a fast own test inside a 2.3 s once-fixture. The shared-state
  scenarios with `-a` have the same outcomes and test order as main, with no stages. The cleanup scenario documents the
  limit of selected tests.
- A nightly run after the merge shows less time in plan checks.

## Implementation

1. MC-0088: the stages, the tests, the report and the docs.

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
