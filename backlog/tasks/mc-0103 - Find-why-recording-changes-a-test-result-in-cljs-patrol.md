---
id: MC-0103
title: "Find why recording changes a test result in cljs-patrol"
status: Review
labels: ["run", "bug"]
priority: high
created_date: "2026-12-11"
updated_date: "2026-12-11"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

In cljs-patrol (commit b0075a5), the baseline's recording of which tests call each function fails twice, so the runner
falls back to a plain run and turns off test selection: every mutant runs all 1794 tests. A full baseline runs the tests
three times (41 s of failed recordings, then a 72 s plain run), and every mutant is slow. The same happens on v0.1.6.

- Failing test: `cljs-patrol.integration.analysis-test/full-analysis-test`, at `analysis_test.clj:48`:
  `(= 1 (count (:defattrs-as-data spade-result)))` gets 2 under recording. It passes in a plain run.
- It fails with the target `cljs-patrol.groups.reagent` or `cljs-patrol.groups.spade`, and passes with
  `cljs-patrol.groups.colors` or `cljs-patrol.parser`.
- Reproduce: `clojure -M:clj-kondo-deps:test:mutate cljs-patrol.groups.spade -t cljs-patrol.integration.analysis-test`
  in cljs-patrol.

Guess: recording replaces each var of the target with a wrapper. Code that captured a function value at load time, or
compares functions by identity, then sees two functions for one var.

### Fix

Find the exact cause. Fix it in the runner when the wrapper changes what correct code does, with a test project that
reproduces it. If cljs-patrol's code relies on something the runner cannot keep, name the line, say so in the guide, and
make the console note say what to look for.

<!-- SECTION:DESCRIPTION:END -->

## Cause

Found by the cljs-patrol session, 2026-12-11:

- `parser.clj`, `collect-handlers` (around line 743), removes duplicate handler functions of all enabled groups with a
  `seen` set, by function identity.
- `groups/reagent.clj:611`: `(def ^:private spade-handle-list (get (group/parse-handlers spade/group) :handle-list))`
  captures the spade group's `handle-list` function once, at load time. The reagent group lists it in its own handlers
  (line 873).
- `groups/spade.clj:365`: `(parse-handlers [_] {:handle-list handle-list})` reads the var at call time.

In a plain run both are one function, so the set keeps one. Recording wraps the vars of the target namespace, so with
`groups.spade` or `groups.reagent` as the target the two values differ, the spade handler runs twice, and each
`defattrs` declaration is collected twice. cljs-patrol fixes it on their side by reading spade's handler at call time.

A wrapper cannot keep identity with a copy taken before it was installed. The runner's part is to make such a case easy
to find.
