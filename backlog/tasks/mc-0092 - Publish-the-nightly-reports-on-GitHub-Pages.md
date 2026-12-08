---
id: MC-0092
title: "Publish the nightly reports on GitHub Pages"
status: Idea
labels: ["ci", "report"]
created_date: "2026-12-08"
updated_date: "2026-12-08"
references: []
dependencies: ["MC-0087"]
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

The nightly reports are a zip artifact. To see a page, a reader downloads and unzips it.

### Fix

- The nightly workflow also publishes `nightly/pages` to the repository's GitHub Pages site, with
  `actions/upload-pages-artifact` and `actions/deploy-pages`, so the last report opens in the browser.
- The landing page is the index of MC-0087, which links each target's page.
- The job summary links the published pages.
- The pull request check keeps its artifact only, so a pull request does not replace the nightly pages.

### Notes

- The owner turns GitHub Pages on once, with "GitHub Actions" as the source, in the repository settings.
- The repository is public, so the pages are public. They show the runner's own code, which is public already.

<!-- SECTION:DESCRIPTION:END -->
