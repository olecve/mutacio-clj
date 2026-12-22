---
id: MC-0127
title: "Describe a worker or baseline failure whose exception has no message"
status: Next
labels: ["run", "bug"]
priority: medium
dependencies: []
created_date: "2026-12-22"
updated_date: "2026-12-22"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

MC-0120 fixed a restore error with no message. The same `(ex-message e)` gives `nil` in three more places:

- `src/mutacio/worker.clj:85`: a failed worker load replies `{:failure nil}`. The transport accepts it, and the
  coordinator marks the worker loaded. The run then stops later with a misleading protocol error.
- `src/mutacio/main.clj:590`: a failed baseline gives `:stopped nil` and `:baseline-failure nil`. The summary has
  `:exit 2`, but `report/exit-code` returns 0, so the child coordinator reports an exit code mismatch.
- `src/mutacio/worker.clj:109`: a failed baseline job replies `:failure nil`, which fails validation as
  `Invalid baseline worker message.` and loses the cause.

### Fix

One helper that gives the message or, when there is none, the class name, used in each catch and its log line. Reject a
present `:failure` key whose value is `nil` in `transport.clj`.

### Acceptance checks

- [ ] A regression test for each place throws an exception with no message and fails without the fix.

### Origin

The astra review of the MC-0120 change, 2026-12-22.

<!-- SECTION:DESCRIPTION:END -->
