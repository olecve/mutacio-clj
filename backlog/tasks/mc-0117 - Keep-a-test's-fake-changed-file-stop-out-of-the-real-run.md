---
id: MC-0117
title: "Keep a test's fake changed-file stop out of the real run"
status: Next
labels: ["tests", "ci"]
priority: high
dependencies: []
created_date: "2026-12-18"
updated_date: "2026-12-18"
references: ["https://github.com/olecve/mutacio-clj/actions/runs/50311274957"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The nightly run 50311274957 of 2026-12-18 stopped `mutacio.main` at 340 of 451 mutants:

```text
Stopped early: changed ["changed.txt"] The cache has no outcome of this mutant, so the next run runs it again.
```

`changed.txt` is a name from `main_test`: tests fake a changed file with it, such as with
`(with-redefs [guard/look (constantly ["changed.txt"])] ...)`. A mutant let such a test's stop reach the real run. The
log does not name the mutant: it stopped after the definition at line 340 of the progress, and 111 mutants did not run.

### Fix

Find the mutant: rerun the definitions after that point, or read the report's `:trace` and `:unreached`. Then make the
test keep its fake stop inside its own run, such as by its own state in place of a shared var.

### Acceptance checks

- [ ] The mutant is named, and a regression test fails without the fix.
- [ ] A nightly run checks all mutants of `mutacio.main` with no early stop.

### Origin

The first parallel nightly, 2026-12-18.

<!-- SECTION:DESCRIPTION:END -->
