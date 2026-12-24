---
id: MC-0140
title: "Give the cancel test's child JVM time to start"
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

A test in `test/mutacio/main_test.clj` (about line 6157) starts a JVM and waits 15 seconds for its ready file. The 15
seconds cover the JVM start, loading the namespaces, the first target and its report write. On a busy runner this can
take longer, and the test fails before the second target is ready. Other tests allow 60 seconds for a JVM start.

### Evidence

The second astra review of PR 78 found it as a timing risk; no timeout was seen. It was there before PR 78.

### Fix

Allow 60 seconds for the ready file, and keep the short wait for the end of the process.

### Acceptance checks

- [x] The test allows 60 seconds for the child JVM to be ready.

### Origin

The second astra review of PR 78, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
