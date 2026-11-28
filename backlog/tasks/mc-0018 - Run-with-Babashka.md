---
id: MC-0018
title: "Run with Babashka"
status: Idea
labels: ["cli"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner needs a JVM, and the start of a JVM takes seconds.

### Why

mutator and clj-mutate support Babashka. A short run, such as `-s` on a small change, could start faster.

### Fix

Check which namespaces the runner needs that Babashka does not have, such as `clojure.test` instrumentation and
rewrite-clj.

### Notes

The warm-JVM design of ADR 0001 may not fit. Decide after the check.

<!-- SECTION:DESCRIPTION:END -->
