---
id: MC-0022
title: "Add a changelog"
status: Done
labels: ["docs"]
created_date: "2026-11-28"
updated_date: "2026-12-24"
references: ["https://github.com/olecve/mutacio-clj/pull/77"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The tags `v0.1.0` and `v0.1.1` have no notes, so a user cannot see what changed.

### Why

cljs-patrol keeps a `CHANGELOG.md`. A user who bumps the tag needs to know what changed.

### Fix

Add `CHANGELOG.md` with one section per tag, newest first, and add a line for each change that a user can see.

<!-- SECTION:DESCRIPTION:END -->
