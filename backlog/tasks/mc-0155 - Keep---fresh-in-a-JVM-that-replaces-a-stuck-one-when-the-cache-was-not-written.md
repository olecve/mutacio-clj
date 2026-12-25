---
id: MC-0155
title: "Keep --fresh in a JVM that replaces a stuck one when the cache was not written"
status: Idea
labels: ["bug", "cache"]
priority: medium
dependencies: []
created_date: "2026-12-25"
updated_date: "2026-12-25"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`resume-target` in `src/mutacio/main.clj` starts each replacement JVM without `:fresh`, so it reuses the cache that the
stuck JVM wrote. When that JVM could not write the cache, such as when its first mutant got stuck and the write failed,
the replacement reads the previous run's cache instead and reuses its old outcomes, also of mutants that still need to
run. The stop message after a failed drop tells the user to run with `--fresh`, which then does not help.

### Evidence

The astra review of the MC-0146 change reproduced a replacement JVM that reused both old outcomes. It was there before
MC-0146.

### Fix

Let a replacement JVM reuse only a cache that this command wrote. When the command has not written it, keep `--fresh`
for the replacement, or stop with a cache warning.

### Acceptance checks

- [ ] A test: with `--fresh`, the first mutant gets stuck and the cache write fails, and the replacement JVM runs the
      remaining mutants instead of reusing old outcomes.

### Origin

The astra review of the MC-0146 change, 2026-12-25.

<!-- SECTION:DESCRIPTION:END -->
