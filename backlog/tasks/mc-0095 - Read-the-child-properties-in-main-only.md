---
id: MC-0095
title: "Read the child properties in -main only"
status: Done
labels: ["run", "bug"]
priority: high
created_date: "2026-12-08"
updated_date: "2026-12-08"
references:
  - https://github.com/olecve/mutacio-clj/pull/46
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A new JVM that a run starts gets `-Dmutacio.child=true` and `-Dmutacio.tests-selected=true`, and `run-cli` read them
from the system properties. When the runner checks its own code, its tests call `run-cli`. In a new JVM after a stuck
mutant (ADR 0016), those tests took on the properties: they ran as children, with no handoff and no warning about
left-out test namespaces, and failed. The new JVM's baseline failed, so the rest of `mutacio.main` did not run. The
check of PR 45 failed this way: a stuck mutant in `resume-target` at 678:10, then "its JVM ended with exit code 2 and
wrote no report". A user's tests do not call `run-cli`, so only a run of mutacio on itself is affected.

### Fix

`-main` reads the properties and passes them to `run-cli` as `{:in-child? … :tests-selected? …}`. `run-cli` with three
arguments gets neither, so a test that calls it in such a JVM behaves as in any JVM.

<!-- SECTION:DESCRIPTION:END -->

## Verification

- `run-cli-ignores-the-child-properties-of-its-jvm` sets both properties and calls `run-cli`: on main it ran as a child
  and gave no warning; now it does neither.
- `child-tests-do-not-repeat-the-left-out-tests-warning` passes `{:tests-selected? true}` instead of setting the
  property.
