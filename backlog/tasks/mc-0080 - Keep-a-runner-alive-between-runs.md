---
id: MC-0080
title: "Keep a runner alive between runs"
status: Idea
labels: ["run", "cache"]
created_date: "2026-12-04"
updated_date: "2026-12-04"
references: []
dependencies: ["MC-0074"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Each run starts a JVM, loads the targets and the tests, and runs the baseline before the first mutant. On a consumer
project and on mutacio itself this takes 75 to 140 s (2026-12-04). Agents run many short check rounds in a row after
small edits, so they pay it again and again.

### Idea

Keep the runner alive between runs, as a server for one project, with the targets and the test namespaces loaded and the
record of test calls in memory. A later run after an edit:

- skips the JVM start, the loading and the baseline pass;
- loads again only the namespaces that changed;
- runs the mutants of the changed definitions, as `--iterate` does.

This is the larger form of MC-0074, which keeps the record of test calls in the cache across runs. Do MC-0074 first: it
gets much of the gain with no process to manage.

### Questions

- When the record of test calls no longer holds: a test or source file changed. The cache's file hashes can decide it.
- One server for each project folder, and how a run finds it. The worker JVMs of ADR 0011 and the isolation rules of ADR
  0014 (MC-0068) apply: a run must not use another run's server or workers.
- A stuck mutant thread stays in the server's JVM. A fresh worker JVM can replace the JVM that holds it, as ADR 0013
  plans for workers, and as MC-0084 does for a run (ADR 0016).
- Reloading a changed namespace leaves old vars and state behind; how far that can change outcomes.

<!-- SECTION:DESCRIPTION:END -->

## Changes 2026-12-11

[MC-0106](mc-0106%20-%20Spike-keep-fresh-worker-JVMs-warm-under-a-supervisor.md) takes the speed part of this idea
without its reload risk: a supervisor keeps fresh workers warm and replaces them after each run or edit, instead of
reloading changed namespaces into a JVM that ran tests. Keep this task as Idea until the spike reports.
