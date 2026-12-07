---
id: MC-0038
title: "Accept a qualified function name as the target"
status: Done
labels: ["cli"]
priority: high
created_date: "2026-11-28"
updated_date: "2026-12-07"
references:
  - https://github.com/olecve/mutacio-clj/pull/33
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

## Implementation

- Qualified targets select definitions per namespace. Names of one namespace share a target in first-appearance order. A
  plain namespace selects the whole namespace. Both JVM modes keep each target's names, cache and reports separate.
- `-d` adds names with one target namespace. With several namespaces, its error asks for qualified names. `--apply`
  rejects qualified names. Unknown names keep the existing setup error.
- The usage, option table, README, guide and reference show qualified targets and the several-namespace example.

## Verification

- All eight new CLI tests failed on main's unchanged source: 20 failures and 0 errors. They cover one definition,
  grouping in both JVM modes, plain-name precedence, `-d` merging and errors, and unknown names.
- `clojure -M:test`: 474 tests, 1,745 assertions, 0 failures and 0 errors. Cljfmt passed. Clj-kondo: 0 errors and 0
  warnings. Prettier 3.9.9 passed for all Markdown files.
- The first mutation pass checked every changed definition against `mutacio.main-test` with `--fresh`: 67 of 68 mutants
  killed. Only `usage-errors` needed all tests, which killed 26 of 27 and kept the same survivor.
- That `some -> every?` mutant cannot differ: the count check leaves exactly one target, so both have the same truth
  value. A skip marker states why. A fresh own-test check then killed all 26 remaining `usage-errors` mutants. All 67
  applicable mutants are killed, with no timeouts or unviable mutants. `usage` has no applicable operator.
- Mutation runs were serial. The sandbox rejected `nice`'s priority change, so the checks ran at normal priority. The
  mutation cache was removed after verification.
