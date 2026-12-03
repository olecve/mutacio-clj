---
id: MC-0006
title: "Run several namespaces in one command"
status: Done
labels: ["cli"]
created_date: "2026-11-25"
updated_date: "2026-12-03"
references:
  - https://github.com/olecve/mutacio-clj/pull/14
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner takes one target namespace per command. A full run needs a script around it, such as `bin/mutate-self`
(MC-0052), and each command starts a JVM, loads the test namespaces and runs a baseline again.

### Why

One command for a full run makes the full run and the CI report simple, and does the shared work once.

### Fix

[ADR 0010](../../docs/adr/0010-run-several-targets-in-one-command.md), first step:

```text
clojure -M:test:mutate                          ;; every namespace under --src-dir, src by default
clojure -M:test:mutate app.core app.util -s main
```

- Several targets, or none for every namespace under `--src-dir`, all in one JVM, one after the other. Each target keeps
  its own baseline, cache file, guard snapshot and report. One line for each target and the totals at the end.
- `:mutate/skip "REASON"` in an `ns` attribute map leaves the namespace out when the runner finds the targets. A named
  target still runs. Add it to `run`, `cache`, `guard` and `git` (MC-0024).
- Exit 2 when a target stops, which stops the whole run; else 1 on any gap; else 0.
- `-d` and `--apply` need exactly one named target. With more than one target, `-r` and `--html` name a folder.
- Delete `bin/mutate-self`, and point `CLAUDE.md` to the new command.

### Notes

One JVM for each target is MC-0053. One baseline for all targets is MC-0054. Parallel runs are MC-0016.

### Origin

Moved from cljs-patrol CP-0074, where the runner started.

<!-- SECTION:DESCRIPTION:END -->
