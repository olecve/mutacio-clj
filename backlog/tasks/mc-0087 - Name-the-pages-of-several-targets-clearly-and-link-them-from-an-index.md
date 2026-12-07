---
id: MC-0087
title: "Name the pages of several targets clearly, and link them from an index"
status: Next
labels: ["report"]
created_date: "2026-12-07"
updated_date: "2026-12-07"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

With several targets, `--html pages` writes one page for each target, named `<namespace>.html`. For the namespace
`mutacio.html` that is `pages/mutacio.html.html`, which reads like a mistake. Nothing ties the pages together, so a
reader of the nightly artifact (MC-0024) must open each page to find the targets with gaps. The console says
`HTML report written to nightly/pages/mutacio.html.html`.

### Fix

- Each page of a run of several targets is `<namespace>-report.html`, such as `pages/mutacio.html-report.html`. The name
  keeps the namespace.
- `pages/index.html` lists every target of the run in run order: its counts, its score and whether it stopped early,
  with a link to its page. Targets with gaps come first or stand out. It uses the style of the pages.
- The index is written with the pages, once when the run ends (ADR 0016).
- The console says `Page written to pages/mutacio.html-report.html` and `Index written to pages/index.html`.
- One target with `--html FILE` writes exactly that file, as now, and no index.
- ADR 0015 holds the report files of several targets: record the new names and the index there, or in a record that
  replaces that part of it.
- The reference, the guide and the nightly job (`nightly/pages/index.html` in the job summary) say where to start.

### Origin

The first nightly run, 2026-12-07.

<!-- SECTION:DESCRIPTION:END -->
