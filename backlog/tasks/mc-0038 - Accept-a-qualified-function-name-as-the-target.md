---
id: MC-0038
title: "Accept a qualified function name as the target"
status: Next
labels: ["cli"]
priority: high
created_date: "2026-11-28"
updated_date: "2026-12-04"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

To mutate one function, a user names its namespace and the function apart:
`clojure -M:test:mutate my.app.core -d parse-line`.

### Why

A qualified name is how people name a function, and it is one argument to copy from an editor or a stack trace. With
MC-0025, the runner finds the test namespaces by itself, so the command becomes one name.

### Fix

Read a target with a `/` as its namespace plus a `-d` for the name after it:

```bash
clojure -M:test:mutate my.app.core/parse-line
# the same as
clojure -M:test:mutate my.app.core -d parse-line
```

More `-d` options add to that name. `--apply` takes only a namespace, so a qualified name with `--apply` is an error.

Several qualified names, also with `-s`, make one run of several targets, and names of one namespace make one target:

```bash
clojure -M:test:mutate my.a/f my.a/g my.b/h -s HEAD
# my.a with -d f -d g, then my.b with -d h
```

Today `-d` takes only one named target, so an agent that wanted a few definitions of several namespaces split the run
into one command for each namespace and wrote a script around them (feedback from a consumer project, 2026-12-04).

### Notes

Needs MC-0025. Update the usage text, the README, the guide and the reference.

<!-- SECTION:DESCRIPTION:END -->
