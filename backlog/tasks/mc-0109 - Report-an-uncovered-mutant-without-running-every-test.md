---
id: MC-0109
title: "Report an uncovered mutant without running every test"
status: Done
labels: ["run", "cli"]
dependencies: []
created_date: "2026-12-16"
updated_date: "2026-12-18"
references: ["https://github.com/olecve/mutacio-clj/pull/67", "https://github.com/olecve/mutacio-clj/pull/67"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When no test calls a definition in the baseline, the plan is `:uncovered` and each of its mutants runs every test. When
they all pass, the outcome is `:no-coverage`. With a baseline of 11 minutes in CI, each such mutant costs about 11
minutes. `worker-main` in PR 58 ran only in a child JVM, so no test in the runner's JVM called it. Its mutants, about 8
by an estimate, would have added about 87 minutes to a job with a limit of 60.

### Fix

- Add an option that reports such a mutant as `:no-coverage` at once, without a test run. The default stays as it is.
- Use it in the pull request workflow. Decide whether the nightly run keeps the full check, as a safety net.
- Keep `:every` as it is: a definition that the baseline could not record, or that something outside a test called,
  still runs every test.
- Say in the report that no test ran for the mutant. Put the option in the cache key, or do not cache the outcome, so a
  later run without the option does not reuse it.

### Risk

Test selection can miss a call, such as one through a function value that a `def` captures at load time. Then the option
reports `:no-coverage` for a mutant that a test would kill. That is a false alarm, never a false kill.

### Acceptance checks

- [x] With the option, a mutant of a definition that no test calls gets `:no-coverage` and starts no test.
- [x] Without the option, nothing changes.
- [x] A definition with the plan `:every` still runs every test with the option.
- [x] An outcome from a run with the option is not reused by a run without it.
- [x] The reference and the guide describe the option and its risk.

<!-- SECTION:DESCRIPTION:END -->

## Implementation notes

- Add `--trust-coverage` for `:uncovered` plans only. Keep the existing plan rules and ADR 0017 stages.
- Skip mutant loading and tests. Mark the EDN result `:tests-run? false` and measure whole milliseconds.
- Exclude these results from reusable cache outcomes. Keep the key, other outcomes and gap history unchanged.
- Keep no coverage in the report and progress counts, also beside a cached kill of the same definition.
- Print one count per command in the parent and one per target page.
- Forward the flag through `child-args`, including replacements. Leave the restart functions unchanged.
- Use the flag in the pull request workflow. Keep nightly's full check as the safety net.
- Document missed calls and false alarms in the reference and guide.
- The CI job summary shows the count beside the survivors, per target and in total.
- Catch 30 hand-planted bugs with named fast tests.
- The full suite passes: 1104 tests, 0 failures.
