---
id: MC-0151
title: "Find why the live failure dump test sometimes sees no worker"
status: Idea
labels: ["test", "flaky"]
priority: low
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/actions/runs/51611928418/job/159526061342"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`live-failures-dump-before-kill-including-a-jvm-that-acknowledged-stop` in `test/mutacio/socket_worker_io_test.clj`
failed once in CI. In one phase the fake worker was no longer alive and was already destroyed when the dump ran, so
there was no dump and no `THREAD DUMP SECRET` in `workers/2.log`:

```
FAIL (socket_worker_io_test.clj:861) expected: (deref alive?)            actual: false
FAIL (socket_worker_io_test.clj:861) expected: (zero? (deref destroyed)) actual: 1
FAIL (socket_worker_io_test.clj:869) expected: (= [:dump] (deref events)) actual: []
FAIL (socket_worker_io_test.clj:872) THREAD DUMP SECRET not in workers/2.log
```

### Evidence

The test job of PR 81 on commit `d04e37d`. PR 81 does not change the socket worker code. It passed in the 40 test runs
before it.

### Fix

Find what ends or destroys the fake worker before the dump on a slow runner, and make the test wait for the state it
needs, with a short limit.

### Acceptance checks

- [ ] The cause is known, and the test no longer depends on that timing.

### Origin

CI of PR 81, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
