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

The classpath directories under the working directory count too, so a `spec/` folder on the classpath is covered. But a
test that reads files outside these paths and the classpath, such as fixtures in another folder, can get a stale cached
outcome.

### Fix

```clojure
;; read the watched paths from the classpath plus a config, for example .mutacio.edn
{:watch ["src" "test" "fixtures"]}
```

### Notes

Folders that are not there change nothing today, so this is a gap only for tests that read files outside them.

<!-- SECTION:DESCRIPTION:END -->
