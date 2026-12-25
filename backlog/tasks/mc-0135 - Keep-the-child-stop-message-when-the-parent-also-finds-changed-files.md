---
id: MC-0135
title: "Keep the child's stop message when the parent also finds changed files"
status: Done
labels: ["guard", "report"]
priority: low
dependencies: []
created_date: "2026-12-23"
updated_date: "2026-12-25"
references: ["https://github.com/olecve/mutacio-clj/pull/76", "https://github.com/olecve/mutacio-clj/pull/82"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

After a stuck mutant, a replacement JVM runs the rest of the target. When the child stops with `:files-changed`,
`handoff-stop` in `src/mutacio/main.clj` (about lines 1210 to 1229) checks the parent's guard on the child's summary
too. If the parent's guard finds the same change, `(merge summary stop {:exit 2})` replaces the child's `:stopped` text
with the parent's. The new text blames the handoff's stuck mutant and loses what the child said, such as the sentence
that a later stage check also got stuck.

### Evidence

The second astra review of PR 76 reproduced it in memory.

### Fix

When the child's summary already stops with `:files-changed`, keep its `:stopped` text and still drop the stuck mutant's
cached outcome. Or join both texts.

### Acceptance checks

- [x] A test: a child stops with `:files-changed` and its own text, the parent's guard finds the same change, and the
      final stop keeps the child's text.

### Origin

The second astra review of PR 76, 2026-12-23.

<!-- SECTION:DESCRIPTION:END -->
