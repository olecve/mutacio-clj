---
id: MC-0152
title: "Keep a propagated cancellation from being read again without a limit"
status: Idea
labels: ["bug", "file-guard"]
priority: medium
dependencies: []
created_date: "2026-12-25"
updated_date: "2026-12-25"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The file check reads a failure's message within a time limit, and lets an interrupt or a cancellation through. But
`with-resources` in `src/mutacio/lock.clj` (about lines 290 and 291) catches that same exception and calls `ex-message`
on it, with no limit, to wrap it with the lock times. A wrapped cancellation whose `getMessage` blocks then hangs the
command. A `getMessage` that is interrupted can also clear the interrupt flag that the check restored.

### Evidence

The astra review of the MC-0145 change reproduced both through `handoff-stop` and `with-resources`. A 100 ms inspection
limit still let a 350 ms message wait through, and the interrupt case ended with the flag cleared. It was there before
MC-0145.

### Fix

Let an interrupt or a cancellation pass through `with-resources` without reading its message again, and keep the lock
times another way. Check that the command line's last catch does not format it either.

### Acceptance checks

- [ ] A test: a wrapped cancellation whose `getMessage` blocks passes through `with-resources` within a short limit,
      with the interrupt flag kept.

### Origin

The astra review of the MC-0145 change, 2026-12-25.

<!-- SECTION:DESCRIPTION:END -->
