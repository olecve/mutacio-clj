---
id: MC-0023
title: "Support ClojureScript"
status: Idea
labels: ["run"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner reads and mutates Clojure only. ClojureScript code cannot be checked.

### Why

Many projects with `.cljs` code have the same need. Heretic plans ClojureScript support, and mutator and clj-mutate
accept `.cljs` with a custom test command.

### Fix

Study what a warm-runtime design needs in ClojureScript: evaluating one form in a running build, such as shadow-cljs
with a REPL, and running the tests in Node or a browser.

### Notes

Not critical for now.

<!-- SECTION:DESCRIPTION:END -->
