---
id: MC-0084
title: "Go on in a new JVM after a stuck mutant"
status: Next
labels: ["run", "bug"]
priority: high
created_date: "2026-12-07"
updated_date: "2026-12-07"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

A mutant that makes a test loop forever, and that the test thread does not stop on an interrupt, stops the run with exit
code 2. Since MC-0078 this is fine for the last mutant. A stuck mutant in the middle loses the rest of the run.

On a consumer project with v0.1.5 (2026-12-07), one target with `-s REF`: mutant 19 of 118 turned a predicate around in
a loop that walks up a tree, so it recurred forever at the root. The run stopped with 17 killed, 1 survived, 1 timed out
and 99 not run, exit code 2.

The cache keeps the outcomes and the stuck mutant counts as caught, so the same command again goes on from mutant 20.
But the user must know that, and a run with several stuck mutants needs as many commands.

### Fix

Before milestone `m-0` brings worker JVMs (MC-0063 replaces a stuck worker), go on in a new JVM:

- When a mutant leaves a test thread that does not stop, count it as caught (timed out), as now, and end that JVM.
- Start a new JVM for the same target with the same options. It reuses the cache, so it runs only the mutants that are
  left.
- Do this in the parent of `--jvm-per-target`, and in a plain run by running the work in a child JVM after a stuck
  mutant. Limit the restarts, such as 5 for a target, and stop with exit code 2 after the limit.
- The summary and the EDN report say how many times the run started a new JVM and for which mutants.

### Notes

- A plain run with no stuck mutant keeps one JVM. Only a stuck mutant costs a JVM start, a load and a baseline.
- MC-0063 makes this part of the worker pool later; this task should share its rules for the limit and the report.
- Until then, the stop message already says that the next run runs the rest.

### Origin

Report from a run of v0.1.5 on a consumer project, 2026-12-07.

<!-- SECTION:DESCRIPTION:END -->
