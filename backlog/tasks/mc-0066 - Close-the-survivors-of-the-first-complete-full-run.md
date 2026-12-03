---
id: MC-0066
title: "Close the survivors of the first complete full run"
status: Done
labels: ["code"]
created_date: "2026-12-03"
updated_date: "2026-12-03"
references:
  - https://github.com/olecve/mutacio-clj/pull/20
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The first complete full run of our own code, `clojure -M:test:mutate --fresh` on commit `1923842`, took 1859 s and had 3
survivors in 730 mutants:

- `main/mutate`, `when -> when-not` and `seq -> empty?` on `(when (seq done) (println))`: the blank line between two
  targets. No test checks it, and no reader needs it, since each target starts with its own line.
- `main/namespaces-in`, `first -> last`: the check of a `data_readers` file asked for one path part, and then took the
  first part. With one part, the first and the last are the same.

### Fix

As the three ways to close a gap say (MC-0065), the code changes, not the tests:

- The blank line between targets goes, in one JVM and with `--jvm-per-target`, so the two modes print the same.
- `namespaces-in` leaves out the paths `["data_readers.clj"]` and `["data_readers.cljc"]` with a set, so no check of the
  size is left.

<!-- SECTION:DESCRIPTION:END -->
