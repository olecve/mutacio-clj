---
id: MC-0088
title: "Check the tests of a definition in stages"
status: Done
labels: ["run", "performance"]
priority: high
created_date: "2026-12-08"
updated_date: "2026-12-08"
references:
  - https://github.com/olecve/mutacio-clj/pull/41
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
3. Run each mutant against the first stage. A failure kills it.
4. Only when a mutant passes the first stage: check the full plan once without a mutation, then run that mutant, and
   each later one that passes the first stage, against the rest.

Each definition checks its own stages. A retry after expansion runs the whole selected plan. The own-test run gets a
timeout that includes fixture time, from the full checked plan or the baseline. ADR 0017 records the decision.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- `run.clj` splits ordered selected tests at namespace boundaries. `first-stage-min-ms` is 1000 ms.
  `first-stage-fraction` is 0.1. The budget is the larger value. The floor keeps short plans together. The fraction
  scales to large plans without checking every slow integration test first. At least one namespace group runs. Keeping
  each group whole preserves once-fixtures and state between tests in that namespace. Missing times keep one stage.
- The first stage is checked without a mutation. A fast kill ends the mutant. A passing mutant triggers one full
  unmutated check per definition. Both checks keep the existing fallback and stuck rules. The first expanded mutant
  replays the prefix after the full check, since that check can change state. Later mutants keep their prefix state and
  run only the remaining tests. A retry after expansion replays the whole selected plan. Default timeouts use the stage
  that ran. The own-test timeout uses the full checked plan's limit, or the baseline's limit before that check. Explicit
  timeouts stay fixed.
- Each definition keeps its own checked stages. The memo by ordered test list was removed in round 1: a mutant can
  change shared test state before the next definition checks the same tests.
- `main.clj` reports `:plan-stages` beside `:plan-ms`. Each stage records its tests, decision and time. Stage times sum
  to the definition's `:plan-ms`. The cache keeps none of these metrics.
- The reference and guide describe the stages, replay, timeouts, shared-state limit and report keys. ADR 0017 stays
  Proposed.

## Verification before round 1

- The runner tests compare the same project with staged checks and an eager full check. Fixed baseline times make stage
  boundaries repeatable. They cover fast kills, slow-only kills, survivors, a survivor that needs prefix state, fallback
  from either stage, `state-between-tests`, and a full plan that loops. They also cover namespace boundaries, the
  budget, missing times, test order, checks per definition, and default and explicit timeouts, including a
  remaining-stage retry.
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

## Round 1 review fixes

This section records round 1. Round 2 below supersedes its kill confirmation and own-test timeout decisions.

All four findings came from PR 41's staged checks and are fixed in this worktree:

1. A shared atom left dirty by a mutant of `width` made a later mutant of `height` look killed. Each definition now
   checks its own stages, so the next check finds the dirty state and falls back to every test.
2. A fast test set an atom that a later namespace reset. Splitting the plan omitted that cleanup before the first
   mutant. Kill confirmation now discards the false kill and switches the definition to every test.
3. The first stage produced a token that the rest consumed before a transient timeout. A retry now replays the full
   selected plan, so the rest gets a fresh token.
4. A passing own test took 2.5 s but got the fast stage's limit of about 2 s. Its timeout now comes from its own
   baseline time, so the report still lists the mutant as killed only by another namespace.

There is one regression test per finding in `run_test.clj`, plus one for the cost of a confirmed kill and the fallback
of an unconfirmed kill. The `staged-state` project supplies the shared atoms, cleanup, token and 2.5 s own test. The
existing `staged-plan` project checks the extra confirmation run. The five tests failed against HEAD before the fixes:
15 assertion failures and no errors across 20 assertions. The HEAD runner is also checked with a temporary classpath
overlay, without switching branches.

The final checks passed:

- `clojure -M:test`: 539 tests, 2153 assertions, zero failures and errors.
- `clojure -M:cljfmt check src test test-projects`: passed after `cljfmt fix`.
- `clojure -M:clj-kondo --lint src test test-projects`: zero warnings and errors.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed with Node v24.22.3 on `PATH`. The cached package was used
  with `npm_config_offline=true` after the registry request stalled.
- `git diff --check`: passed.

The parser measurement ran once after these checks:

```bash
nice clojure -M:test:mutate mutacio.parser --fresh --report /private/tmp/mc0088-round1-parser.edn
```

| Measured time                               |      Main | After round 1 |
| ------------------------------------------- | --------: | ------------: |
| Baseline                                    | 202.591 s |     273.495 s |
| Target phase, excluding the shared baseline | 456.066 s |       3.439 s |
| Plan checks, within the target phase        | 455.009 s |       1.897 s |
| Baseline plus target phase                  | 658.657 s |     276.934 s |

The report has the same 25 mutant IDs and outcomes as the saved main report: all killed, with the same load flags,
far-kill flags and stuck flags. Two `child-locs` mutants have a different killing test under this run's timing order:
`written-children-drop-uneval-forms` instead of `child-locs-are-the-children-in-order`, both in `mutacio.parser-test`.
There are no survivors, timeouts, unviable mutants or uncovered mutants. Each of the eight definitions checks its own
first stage. No full stage was needed. All 25 test kills were confirmed; none was unconfirmed. The baseline includes 539
tests. These are report times, not total command wall times. The sandbox again rejected `nice`'s priority change; the
command completed with exit 0.

The report, log, HEAD regression failures and comparison are in `/private/tmp/mc0088-round1-parser.edn`,
`/private/tmp/mc0088-round1-parser.log`, `/private/tmp/mc0088-round1-head-overlay.log` and
`/private/tmp/mc0088-round1-comparison.edn`. No commit, push, branch switch, Codex review or additional mutation run was
made.

## Round 2 decision

Remove kill confirmation: an isolated rerun can cache state that hides the next mutant, even with `-a`. Selected tests,
in stages or not, assume each test namespace leaves shared state as it found it. Tests that depend on another namespace
for setup or cleanup need `-a`, which runs every test for each mutant in the usual order, without stages, as on main.

The runner keeps a check per definition and replays the whole plan on a retry after expansion. The own-test timeout now
uses the full checked plan's limit, or the baseline's limit before that check, so fixture time counts. A larger retry
limit and an explicit timeout still apply.

The confirmation-cost/fallback regression is removed. The later-namespace cleanup regression now documents the limit
with `-a`. Staged event and timeout assertions no longer expect confirmation calls. New regressions cover the usual
order and outcomes with `-a`, confirmation caching that hides the next mutant, and a 0.3 ms own test inside a 2.3 s
once-fixture, before and after expansion. Against HEAD, the three new tests give six assertion failures and no errors:
the next mutant survives, extra tests run after a kill, and the fixture loses `:own-tests-passed?` in both paths.

The final checks passed:

- `clojure -M:test`: 540 tests, 2167 assertions, zero failures and errors.
- `clojure -M:cljfmt check src test test-projects`: passed after `cljfmt fix`.
- `clojure -M:clj-kondo --lint src test test-projects`: zero warnings and errors.
- `npm exec --yes prettier@3.9.9 -- --check "**/*.md"`: passed with Node v24.22.3 on `PATH`. The cached package was used
  with `npm_config_offline=true` after a registry request stalled.
- `git diff --check`: passed.

A temporary classpath overlay of `origin/main`'s runner and command passes all 27 assertions of the three new
regressions. The overlay supplies unused stage names only so the current test namespace can load. It changes no behavior
in main. No branch switch was needed.

The parser measurement ran once after these checks:

```bash
nice clojure -M:test:mutate mutacio.parser --fresh --report /private/tmp/mc0088-round2-parser.edn
```

| Measured time                               |      Main | After round 2 |
| ------------------------------------------- | --------: | ------------: |
| Baseline                                    | 202.591 s |     253.414 s |
| Target phase, excluding the shared baseline | 456.066 s |       2.697 s |
| Plan checks, within the target phase        | 455.009 s |       1.636 s |
| Mutants, within the target phase            |   0.069 s |       0.080 s |

The same 25 mutant IDs have the same outcomes as the saved main report: all killed. Load, far-kill, stuck, retry and
timeout flags also match. There are no survivors, timeouts, unviable or uncovered mutants. Each of the eight definitions
checks its own first stage; no full stage is needed. 4 killing tests differ with this run's timing order; the comparison
records them. The sandbox rejected nice's priority change; the command completed with exit 0. These are report times,
not total command wall times.

The report, log, HEAD failures, main overlay results, full test results and comparison are in
`/private/tmp/mc0088-round2-parser.edn`, `/private/tmp/mc0088-round2-parser.log`, `/private/tmp/mc0088-round2-head.log`,
`/private/tmp/mc0088-round2-main.log`, `/private/tmp/mc0088-round2-final-tests.log` and
`/private/tmp/mc0088-round2-comparison.edn`. No commit, push, branch switch, Codex review or additional mutation run was
made.
