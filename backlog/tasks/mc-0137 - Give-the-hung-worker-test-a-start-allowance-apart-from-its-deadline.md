---
id: MC-0137
title: "Give the hung worker test a start allowance apart from its deadline"
status: Done
labels: ["test", "bug"]
priority: medium
dependencies: []
created_date: "2026-12-24"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/78", "https://github.com/olecve/mutacio-clj/pull/79"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The hung worker test in `test/mutacio/socket_worker_test.clj` (about lines 245 to 249) gives a worker six seconds. That
deadline covers the JVM start and the handshake too, while the other tests of the file allow 30 seconds for a start. On
a slow or busy machine the start alone can use the six seconds, and the test then fails with another message than the
expected `missing.*worker-load-ms`.

### Evidence

The astra review of PR 78 found it. It was there before PR 78.

### Fix

Wait for the worker to start with the usual start allowance, and only then apply the short deadline of the hung load.

### Acceptance checks

- [x] The test keeps a short deadline for the hung load and allows a slow start.

### Origin

The astra review of PR 78, 2026-12-24.

<!-- SECTION:DESCRIPTION:END -->
