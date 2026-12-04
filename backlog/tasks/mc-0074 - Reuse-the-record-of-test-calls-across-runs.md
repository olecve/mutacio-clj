---
id: MC-0074
title: "Reuse the record of test calls across runs"
status: Idea
labels: ["cache", "run"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Each run that has a mutant to run runs the baseline: all the tests once, to record which tests call each function. On a
suite with integration tests this is slow, so agents name test namespaces with `-t` by hand to keep runs short (feedback
from a consumer project, 2026-12-04). The baseline is skipped only when every outcome comes from the cache, and
`--fresh` always runs it.

### Idea

- Keep the record of test calls, and the time of each test (MC-0054), in the cache, keyed by the hashes of the sources
  and the tests it covers, and use it again while they do not change. A run still checks the tests of each plan without
  a mutation, as `run/test-plan` does, so a record that no longer holds shows.
- Say in the reference how much `-t` saves and when it is worth it.

### Questions

- Which hashes make the key: all test files, or the ones of the tests that call each definition.
- `--fresh` today means "run everything again"; whether it should also drop this record.

<!-- SECTION:DESCRIPTION:END -->
