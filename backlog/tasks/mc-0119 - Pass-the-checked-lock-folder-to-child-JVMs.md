---
id: MC-0119
title: "Pass the checked lock folder to child JVMs"
status: Idea
labels: ["run", "lock"]
dependencies: ["MC-0116"]
created_date: "2026-12-21"
updated_date: "2026-12-21"
references: ["https://github.com/olecve/mutacio-clj/pull/71"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A child JVM and a worker JVM get their lock folder as `-Dmutacio.lock-dir=` with the canonical path of
`(lock/lock-dir)`, read when the child starts (`src/mutacio/main.clj` in `run-child`, `src/mutacio/socket_worker.clj` in
the worker command). The command checks that the lock folder is absolute only when it takes its own locks.

A test that sets `mutacio.lock-dir` to `.` and gets stuck before it puts the old value back leaves `.` in place. A
replacement JVM after a stuck mutant then gets the project folder as an absolute lock folder and can write
`machine.lock` into the project. A review of PR 71 showed the command line with the property changed to `.` after the
locks were taken: `-Dmutacio.lock-dir=/Users/.../mutacio-clj-0116`.

No nightly has shown this yet.

### Fix

Keep the checked lock folder when the command takes its locks, and pass that value to child and worker JVMs. A test
changes the property after the locks are taken and checks the child command line.

Build it only when a nightly shows it, or together with other work on the child command line.

### Acceptance checks

- [ ] A regression test fails without the fix.

### Origin

The second review round of PR 71, 2026-12-21.

<!-- SECTION:DESCRIPTION:END -->
