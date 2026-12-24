---
id: MC-0138
title: "Check the JVM start time against the runtime bean"
status: Done
labels: ["test"]
priority: low
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/78", "https://github.com/olecve/mutacio-clj/pull/79"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The start time checks in `test/mutacio/worker_test.clj` (about lines 198, 199 and 434) accept any number. A
`jvm-start-ms` that returned `1` would pass them.

### Evidence

The astra review of PR 78 found it. The direct test of the private function before PR 78 had the same gap.

### Fix

Compare the start time in the reply with `(.getStartTime (ManagementFactory/getRuntimeMXBean))`.

### Acceptance checks

- [x] A test fails when the start time is not the JVM's start time.

### Origin

The astra review of PR 78, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
