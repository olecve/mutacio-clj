---
id: MC-0116
title: "Keep lock files out of the project when lock-dir breaks"
status: Done
labels: ["tests", "ci"]
priority: high
dependencies: []
created_date: "2026-12-18"
updated_date: "2026-12-21"
references:
  ["https://github.com/olecve/mutacio-clj/actions/runs/50311274957", "https://github.com/olecve/mutacio-clj/pull/71"]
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
depends on timing or order. MC-0117 found another case where a test affected the real run.

### Cause

A scratch JVM reproduced the writes without a mutation run. Its working folder was
`/private/tmp/mc-0116-eofhx4va/repro`, with a copy of `test-projects/` for the test namespaces' fixture reads. Its
classpath came from `clojure -Spath -A:test` in the worktree, with each entry made absolute. After requiring
`mutacio.lock-test` and `mutacio.main-test`, it replaced the root of `lock/lock-dir` with `(constantly nil)` through
`alter-var-root`. It ran each test with `clojure.test/test-vars`, so the fixtures still ran, listed the files, and
deleted the generated files between tests.

All four selected tests passed, with 23 assertions, but wrote these files in the working folder:

- `mutacio.lock-test/resource-locks-count-shared-holders-and-reject-exclusive-probes`: `machine.lock`, `cores.lock`,
  `core-0.lock` and `core-1.lock`.
- `mutacio.lock-test/core-waits-retain-no-partial-allocation-and-stop-at-the-boundary`: `machine.lock`.
- `mutacio.lock-test/same-folder-stops-before-project-cache-or-argument-work`: `<hash>.lock` and `<hash>.live`.
- `mutacio.main-test/run-cli-prints-help`: `<hash>.lock`, `<hash>.live`, `machine.lock`, `cores.lock` and `core-0.lock`.

Both namespaces' fixtures set an absolute temporary lock folder through the system property, but a `lock-dir` that
returns nil bypasses it. `io/file` accepts nil as the parent, and canonicalizing the result puts the files in the
working folder. The tests alone can cause the nightly's changed-file stop. The difference between nights is consistent
with tests running in baseline-time order, but this reproduction does not establish the historical order.

### Fix

Build every generated lock path through one private helper. It calls `lock-dir` through its var and throws a setup error
for nil or a relative path before a file is opened. Keep `lock-dir`'s configured value unchanged. Both the system
property and environment override must name an absolute path, as the reference now states. No existing tests or docs
were found to rely on a relative override.

Tests no longer build lock paths from `lock-dir`: they take them from their own folder, so a mutant of `lock-dir` cannot
send their files into the project. With `lock-dir` returning nil, all of `lock-test` and the lock tests of `main-test`
ran in a scratch working folder and left no file there.

The regression tests `relative-lock-folder-stops-before-writing-files` and `nil-lock-folder-stops-before-writing-files`
replace `open-channel` with a fake that records each path and throws. They check the setup error and that no lock file
was opened. They fail on the code before the fix and pass with it. A fresh JVM with
`MUTACIO_LOCK_DIR=relative-environment-locks` and `--help` exits with code 2 and the setup error.

### Acceptance checks

- [x] A regression test fails without the fix.
- [ ] A nightly run checks all mutants of `mutacio.lock` with no early stop.

### Origin

The first parallel nightly, 2026-12-18.

<!-- SECTION:DESCRIPTION:END -->
