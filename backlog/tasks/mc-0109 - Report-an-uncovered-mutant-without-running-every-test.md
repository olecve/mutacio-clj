---
id: MC-0109
title: "Report an uncovered mutant without running every test"
status: Next
labels: ["run", "cli"]
dependencies: []
created_date: "2026-12-16"
updated_date: "2026-12-16"
references: []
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

- [ ] With the option, a mutant of a definition that no test calls gets `:no-coverage` and starts no test.
- [ ] Without the option, nothing changes.
- [ ] A definition with the plan `:every` still runs every test with the option.
- [ ] An outcome from a run with the option is not reused by a run without it.
- [ ] The reference and the guide describe the option and its risk.

<!-- SECTION:DESCRIPTION:END -->
