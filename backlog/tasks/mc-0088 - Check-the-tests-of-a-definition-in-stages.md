---
id: MC-0088
title: "Check the tests of a definition in stages"
status: Review
labels: ["run", "performance"]
priority: high
created_date: "2026-12-08"
updated_date: "2026-12-08"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The nightly run of 2026-12-07 took 3421 s. Its plan checks took 2946 s and its mutants 225 s. Before the first mutant of
a definition, the runner runs every test that the definition selects once without a mutation. The coverage record maps
each function that an end-to-end test reaches to that test, so the slow tests of `main_test` select almost every
function of the runner. The 28 plan checks of `mutacio.forms` ran 3426 tests, of which 158 were distinct; each check
took about 53 s. The mutants then die on the fast tests first (MC-0079), so the slow tests rarely decide an outcome.

### Fix

Check the selected tests of a definition in stages:

1. Split the selected tests into a cheap first stage and the rest, from the baseline's test times.
2. Check the first stage once without a mutation, as the plan check does now, with its fallback to every test and its
   `:plan-stuck` stop.
3. Run each mutant against the first stage. A mutant that it kills is done.
4. Only when a mutant passes the first stage: check the full plan once without a mutation, then run that mutant, and
   each later one that passes the first stage, against the rest.

Every kill still comes from tests that pass without the mutation. Outcomes match the check of the full plan before the
first mutant. ADR 0017 records the decision.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- `run.clj` splits ordered selected tests at namespace boundaries. `first-stage-min-ms` is 1000 ms.
  `first-stage-fraction` is 0.1. The budget is the larger value. The floor keeps short plans together. The fraction
  scales to large plans without checking every slow integration test first. At least one namespace group runs. Keeping
  each group whole preserves once-fixtures and state between tests in that namespace. Missing times keep one stage.
- The first stage is checked without a mutation. A fast kill ends the mutant. A passing mutant triggers one full
  unmutated check per definition. Both checks keep the existing fallback and stuck rules. The first expanded mutant
  replays the prefix after the full check, since that check can change state. Later mutants keep their prefix state and
  run only the remaining tests. Default timeouts and retries use the stage that ran. Explicit timeouts stay fixed.
- Checked ordered lists share their decision and timeout within one target and run. Different orders and separate runs
  get separate checks. The definition memo keeps its first and full stage decisions as plain data.
- `main.clj` reports `:plan-stages` beside `:plan-ms`. Each stage records its tests, decision, time and reuse. A reused
  stage costs zero milliseconds for that definition. Its original check time is charged once. Stage times sum to the
  definition's `:plan-ms`. Cache entries keep neither timing field.
- The reference and guide describe the stages, replay, reuse, timeouts and report keys. ADR 0017 is left to the owner.

## Verification

- The runner tests compare the same project with staged checks and an eager full check. Fixed baseline times make stage
  boundaries repeatable. They cover fast kills, slow-only kills, survivors, a survivor that needs prefix state, fallback
  from either stage, `state-between-tests`, and a full plan that loops. They also cover namespace boundaries, the
  budget, missing times, memo order and scope, and default and explicit timeouts, including a remaining-stage retry.
- Four focused regression tests against `main` produce 15 assertion failures and no errors. A temporary classpath
  overlay loads `main`'s runner without changing branches. It exposes the eager full check, repeated lists and full
  timeout where the first stage should suffice.
- Lazy checking cannot discover a failing or looping full plan when every mutant dies in the first stage. This is a
  limit of the agreed lazy design. The equality tests cover reached stages; they do not prove unconditional equality to
  eager validation of an unreached full plan.

The measurement ran only `mutacio.parser`, once before and once after, with all tests:

```bash
nice clojure -M:test:mutate mutacio.parser --fresh --report /private/tmp/mc0088-before.edn
nice clojure -M:test:mutate mutacio.parser --fresh --report /private/tmp/mc0088-after.edn
```

| Measured time                               |    Before |     After |
| ------------------------------------------- | --------: | --------: |
| Baseline                                    | 202.591 s | 188.270 s |
| Target phase, excluding the shared baseline | 456.066 s |   1.064 s |
| Plan checks, within the target phase        | 455.009 s |   0.226 s |
| Baseline plus target phase                  | 658.657 s | 189.334 s |

Both reports have the same 25 mutant IDs, all killed. Killing tests, load flags, far-kill flags and stuck flags also
match. Neither run has a survivor, timeout, unviable mutant or uncovered mutant. The after run records eight first-stage
checks, one reused. No full stage was needed. Its baseline includes the 11 new tests: 534 tests instead of 523. The
baseline times are shown separately because the baseline also varies between runs. These are report times, not total
command wall times. The sandbox rejected `nice`'s priority change in both runs; both commands still completed.

Checks:

- `clojure -M:test`: 534 tests, 2130 assertions, zero failures and errors.
- `clojure -M:cljfmt check src test test-projects`: passed, after `cljfmt fix`.
- `clojure -M:clj-kondo --lint src test test-projects`: zero warnings and errors.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed with Node v24.22.3 on `PATH`. The installed package was
  used with `npm_config_offline=true` after registry DNS failed. Prettier fixed the edited Markdown first.
- `git diff --check`: passed.

The reports and comparison are in `/private/tmp/mc0088-before.edn`, `/private/tmp/mc0088-after.edn` and
`/private/tmp/mc0088-comparison.edn`. No commit, push, branch switch, Codex review or further mutation run was made.
