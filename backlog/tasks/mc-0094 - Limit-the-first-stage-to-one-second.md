---
id: MC-0094
title: "Limit the first stage to one second"
status: Done
labels: ["run", "performance"]
priority: high
created_date: "2026-12-08"
updated_date: "2026-12-08"
references:
  - https://github.com/olecve/mutacio-clj/pull/44
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The first stage of a staged plan check (ADR 0017) took the fastest tests within
`max(1000 ms, 10% of the plan's baseline time)`. Since MC-0093 splits a namespace without once fixtures, a long plan
pulled slow end-to-end tests into the first stage: in the nightly run of 2026-12-08, `mutacio.forms` first stages held
about 100 tests and took about 8 s each, and the target took 182 s, against 6 s the run before.

### Fix

The first stage holds the fastest tests that fit in 1 s of baseline time, at least one test, whatever the plan takes.

<!-- SECTION:DESCRIPTION:END -->

## Implementation

- `run/first-stage-tests` uses a fixed budget of 1 s; the share of the plan is gone.
- The reference and the guide state the budget. ADR 0017 gets a dated Outcome; its decision text stays.

## Verification

- `first-stage-budget-is-one-second-whatever-the-plan-takes` fails on main: a plan with tests of 400, 1500 and 18100 ms
  took two tests in the first stage, and now takes one.
- The next nightly run shows the time of `mutacio.forms` and `mutacio.main`.
