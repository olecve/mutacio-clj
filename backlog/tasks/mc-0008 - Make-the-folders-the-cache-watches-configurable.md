---
id: MC-0008
title: "Make the folders the cache watches configurable"
status: Idea
labels: ["cache"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

`source-roots` in `cache.clj` lists the folders of the project the runner started in: `src/`, `test/`, `dev/`,
`resources/`, `test-projects/`, `docs/`, `deps.edn` and `README.md`.

### Why

A project with tests in another folder, such as `spec/`, or that reads fixtures from elsewhere, gets a cached outcome
that is stale.

### Fix

```clojure
;; read the watched paths from the classpath plus a config, for example .mutacio.edn
{:watch ["src" "test" "fixtures"]}
```

### Notes

Folders that are not there change nothing today, so this is a gap only for other layouts.

<!-- SECTION:DESCRIPTION:END -->
