---
id: MC-0116
title: "Keep lock files out of the project when lock-dir breaks"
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

The nightly run 50311274957 of 2026-12-18 stopped `mutacio.lock` after 1 of its 84 mutants:

```text
the tests of the mutant lock-dir/27:3/body->nil changed files in /home/runner/work/mutacio-clj/mutacio-clj, and the
runner did not undo them:
  added cores.lock
  added machine.lock
```

With that mutant, `lock-dir` returns nil, and `(io/file nil "machine.lock")` is a path in the working folder. Code that
takes the folder from `lock-dir` then writes the lock files into the project. It can be a test or the runner itself,
which takes the machine and core locks through the same code while the mutant is loaded. The other 83 mutants of the
target did not run.

The same mutant did not stop the nightly runs of 2026-12-19 and 2026-12-20, on the same code: all 84 mutants ran. So it
depends on timing or order. A likely cause is the runner itself: while the mutant is loaded, it takes its machine and
core locks through the mutated `lock-dir`. MC-0117 found the same kind of problem.

### Fix

Find which code wrote the files. A test takes its lock folder from the JDK, such as `Files/createTempDirectory`, through
the `mutacio.lock-dir` property. If the runner wrote them, it must not depend on a mutated `lock-dir`, such as by
reading the folder once before the first mutant.

### Acceptance checks

- [ ] A regression test fails without the fix.
- [ ] A nightly run checks all mutants of `mutacio.lock` with no early stop.

### Origin

The first parallel nightly, 2026-12-18.

<!-- SECTION:DESCRIPTION:END -->
