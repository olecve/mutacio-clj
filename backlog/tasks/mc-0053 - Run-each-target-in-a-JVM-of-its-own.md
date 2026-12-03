---
id: MC-0053
title: "Run each target in a JVM of its own"
status: Done
labels: ["run"]
created_date: "2026-12-02"
updated_date: "2026-12-03"
references:
  - https://github.com/olecve/mutacio-clj/pull/15
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

After MC-0006, all the targets of a run share one JVM. A stuck mutant stops the targets after it, and state that one
target leaves behind can change the outcome of a later one. Nothing shows when that happens.

### Fix

[ADR 0010](../../docs/adr/0010-run-several-targets-in-one-command.md), second step: `--jvm-per-target` starts a child
JVM for each target, one after the other, with the classpath of the parent:

```text
java -cp <classpath> clojure.main -m mutacio.main TARGET [options] -r <temp>/TARGET.edn
```

- The child gets the JVM options of the parent, such as `-J-Dapp.env=test` or an alias's `:jvm-opts`, from
  `RuntimeMXBean/getInputArguments`. A test checks a property that the tests need. The docs name any option that cannot
  go to a child.
- The parent prints the output of each child, reads its EDN report, and prints the totals and the exit code, as the
  one-JVM mode does. It handles a child that does not start, crashes or hangs.
- A child that stops at a stuck mutant, a plan that stays stuck, or a failed restore ends only that child. The parent
  goes on with the next target, and the exit code is 2. A child that stops because a test changed a file stops the whole
  run, since the children use the same working directory.

### Confirmation

A full run of this repository with `--fresh` gives the same outcomes in the two modes, since the cache key does not hold
the mode. A difference names the target that changes a later one.

<!-- SECTION:DESCRIPTION:END -->
