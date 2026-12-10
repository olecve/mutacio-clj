---
id: MC-0097
title: "Run again only the baseline tests an edit reaches"
status: Idea
labels: ["run", "cache"]
created_date: "2026-12-10"
updated_date: "2026-12-10"
references: []
dependencies: ["MC-0074"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

MC-0074 (PR 47, ADR 0018) reuses the stored baseline only when no file changed. After any edit, the run pays the full
baseline again: about 270 s on this repository and about 2 minutes on the known user project. Agents edit and run again
many times in a row, so this is the next large cost.

### What was tried

PR 47 tried two ways to run again only part of the baseline. Both gave fewer test calls than a full baseline in some
cases, which can turn into false survivors.

1. **Per test, from the record of test calls.** It missed macros, multimethods, literal values that tests read through
   vars, and values computed at load time.
2. **Per test namespace, from a static require graph** of the `ns` forms (as `clojure.tools.namespace` refreshes code).
   Four review rounds found paths the graph cannot see:
   - dynamic loading: `require` in a function, `requiring-resolve`, `resolve`, also through `apply` or a stored
     reference;
   - registrations into another namespace: `defmethod`, `extend-protocol`, `s/def` in the spec registry, `user.clj`;
   - classes: `:gen-class :impl-ns`, `defrecord` and `deftype` classes a test imports;
   - readers: tagged literals, and the namespaces a data reader requires;
   - layout: vector prefix requires, namespaces in folders other than the code folders (such as `dev/`), `.clj` files
     read as data with `slurp`.

   The safe fix for each was a full baseline when any file of the project has such a form. `mutacio.main` calls
   `requiring-resolve`, and the user project has `defmethod` in 14 files, so after an edit both ran the full baseline
   anyway. Measured on this repository after a comment edit in `html.clj`: 0.8 s and 54 tests before the fallbacks, 296
   s and 658 tests with them.

The code and its regression tests (one test project for each case above) are on the branch
`spike/mc-0097-namespace-graph`, commit `12fba23`.

### Questions

- Can a run learn the dependencies instead of guessing them: record which namespaces and vars each test namespace
  touched at run time (var reads, class loads, resource reads), and fall back only for what it cannot record?
- Is it enough to limit each fallback to the code it reaches, such as every test namespace that requires `app.target`
  also depending on a file that registers a `defmethod` on it?
- Or keep the runner alive between runs (MC-0080) and load again only the changed namespaces?

### Done when

- Every case in the list above gives the same test calls as a full baseline, tested through a real run.
- A comment edit in `src/mutacio/html.clj` runs again only part of the baseline, measured as in MC-0074.

<!-- SECTION:DESCRIPTION:END -->
