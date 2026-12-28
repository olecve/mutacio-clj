---
id: MC-0157
title: "Show the shrunk input when a property test kills a mutant"
status: Idea
labels: ["feature", "report"]
priority: low
dependencies: ["MC-0156"]
created_date: "2026-12-28"
updated_date: "2026-12-28"
references: []
---

## Description

<!-- SECTION:DESCRIPTION:BEGIN -->

### Problem

When a `defspec` kills a mutant, the report names only the test. The reader cannot see which input caught the mutant.

### Fix

Keep the shrunk input and the seed that `test.check` reports for the failing property, and show them with the killed
mutant in the EDN report and the page.

### Acceptance checks

- [ ] A test: a mutant that a `defspec` kills has the shrunk input and the seed in its EDN result.

### Origin

An idea from a project that uses mutacio and plans property tests, 2026-12-28.

<!-- SECTION:DESCRIPTION:END -->
