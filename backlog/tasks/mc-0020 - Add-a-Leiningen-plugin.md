---
id: MC-0020
title: "Add a Leiningen plugin"
status: Next
labels: ["ci"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

Leiningen projects cannot use the runner: it needs `deps.edn` and a git dependency.

### Why

Many Clojure projects still use Leiningen. A plugin lets them run `lein mutate`.

### Fix

Add a `lein-mutacio` plugin that adds the runner to the project's test profile and runs `mutacio.main`:

```bash
lein mutate my.app.core -t my.app.core-test -s main
```

### Notes

Needs the Clojars release first (MC-0019). The cache key watches `deps.edn`; a Leiningen project needs `project.clj`
there too (see MC-0008).

<!-- SECTION:DESCRIPTION:END -->
