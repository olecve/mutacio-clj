---
id: MC-0019
title: "Publish to Clojars"
status: Next
labels: ["ci"]
created_date: "2026-11-28"
updated_date: "2026-11-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The runner is a git dependency only. A project must pin a tag and a SHA, and tools that read Maven artifacts cannot get
it.

### Why

A Clojars release lets a project use a plain `{:mvn/version "…"}` dependency, and a Leiningen plugin needs a Maven
artifact (MC-0020).

### Fix

Build a jar with tools.build and deploy it to Clojars on each tag, from CI:

```clojure
net.clojars.olecve/mutacio-clj {:mvn/version "0.2.0"}
```

Pick the group ID first: `net.clojars.olecve` (verified by Clojars) or `io.github.olecve` (needs the GitHub
verification).

### Notes

cljs-patrol ADR 0016 deferred a Clojars release until a user asks for it. That condition is now met. Record the release
process as this repository's next ADR.

<!-- SECTION:DESCRIPTION:END -->
